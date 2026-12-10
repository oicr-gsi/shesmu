package ca.on.oicr.gsi.shesmu.runscanner;

import ca.on.oicr.gsi.prometheus.LatencyHistogram;
import ca.on.oicr.gsi.runscanner.dto.*;
import ca.on.oicr.gsi.runscanner.dto.dragen.DragenAnalysisUnit;
import ca.on.oicr.gsi.runscanner.dto.dragen.DragenPipelineRun;
import ca.on.oicr.gsi.runscanner.dto.dragen.DragenWorkflowRun;
import ca.on.oicr.gsi.runscanner.dto.type.IlluminaChemistry;
import ca.on.oicr.gsi.runscanner.dto.ultima.CramAnalysisFile;
import ca.on.oicr.gsi.runscanner.dto.ultima.UltimaAnalysisUnit;
import ca.on.oicr.gsi.runscanner.dto.ultima.UltimaPipelineRun;
import ca.on.oicr.gsi.runscanner.dto.ultima.UltimaWorkflowRun;
import ca.on.oicr.gsi.shesmu.plugin.cache.InitialCachePopulationException;
import ca.on.oicr.gsi.shesmu.plugin.functions.ShesmuMethod;
import ca.on.oicr.gsi.shesmu.plugin.functions.ShesmuParameter;
import ca.on.oicr.gsi.shesmu.plugin.json.JsonBodyHandler;
import ca.on.oicr.gsi.shesmu.plugin.json.JsonPluginFile;
import ca.on.oicr.gsi.status.SectionRenderer;
import io.prometheus.client.Gauge;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

public final class RunScannerClient extends JsonPluginFile<Configuration> {

  /**
   * The state of how we should be syncing our cache to RunScanner
   *
   * <p>When RunScanner restarts, we have to wait for it to build its cache. We don't want to blow
   * away our cache since that would clear useful records that RunScanner hasn't scanned yet.
   * Therefore, we only clear old entries once we feel confident that Run Scanner's cache is full
   * and we've received it all.
   */
  enum PurgeState {
    /** We are totally synced and everything is good */
    FRESH,
    /**
     * The epoch between us and RunScanner has just detected to be different. We should eventually
     * clear the cache.
     */
    JUST_STALE,
    /**
     * We are not waiting for Run Scanner to finish scanning. We detect that Run Scanner is done
     * when it hasn't added any new runs between our requests.
     */
    WAITING_FOR_SYNC,
    /** RunScanner is synced and we should clear any old data. */
    STALE
  }

  private static final class RunInformation {

    private final Optional<Long> cycles;
    private final int epoch;
    private final Set<Set<Long>> geometry;
    private final int lanes;
    private final Optional<Long> readEnds;
    private final String serialNumber;
    private final Optional<PipelineRun> pipelineRun;
    private final Instant startTime;

    private RunInformation(NotificationDto run, int epoch) {
      lanes = run.getLaneCount();
      geometry = computeGeometry(run);
      readEnds =
          run instanceof IlluminaNotificationDto
              ? Optional.of((long) ((IlluminaNotificationDto) run).getNumReads())
              : Optional.empty();
      cycles =
          run instanceof IlluminaNotificationDto
              ? Optional.of((long) ((IlluminaNotificationDto) run).getScoreCycle())
              : Optional.empty();

      if (run instanceof IlluminaNotificationDto) {
        pipelineRun = latestPipelineRun(((IlluminaNotificationDto) run).getPipelineRuns());
      } else if (run instanceof UltimaNotificationDto) {
        pipelineRun = latestPipelineRun(((UltimaNotificationDto) run).getPipelineRuns());
      } else {
        pipelineRun = Optional.empty();
      }

      serialNumber = run.getContainerSerialNumber();
      startTime = run.getStartDate();
      this.epoch = epoch;
    }

    public Optional<Long> cycle() {
      return cycles;
    }

    public Set<Set<Long>> geometry() {
      return geometry;
    }

    public long lanes() {
      return lanes;
    }

    public Optional<Long> readEnds() {
      return readEnds;
    }

    public String serialNumber() {
      return serialNumber;
    }

    public Optional<PipelineRun> pipelineRun() {
      return pipelineRun;
    }

    public Instant startTime() {
      return startTime;
    }
  }

  static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
  private static final JsonMapper MAPPER =
      JsonMapper.builder()
          .configure(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, true)
          .configure(DateTimeFeature.WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS, false)
          .configure(DateTimeFeature.READ_DATE_TIMESTAMPS_AS_NANOSECONDS, false)
          .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
          .build();
  private static final Gauge fetchOk =
      Gauge.build(
              "shesmu_runscanner_response_ok", "Whether the last request to Run Scanner went well.")
          .labelNames("filename")
          .register();
  private static final LatencyHistogram refillTime =
      new LatencyHistogram(
          "shesmu_runscanner_refill_time", "The time to refill the run cache", "filename");

  /**
   * Determine the correct flow cell geometry for a run
   *
   * @param notificationDto the run description
   */
  private static Set<Set<Long>> computeGeometry(NotificationDto notificationDto) {
    if (!(notificationDto instanceof IlluminaNotificationDto)) {
      return Set.of();
    }
    final var run = (IlluminaNotificationDto) notificationDto;
    // If chemistry is NextSeq or HiSeq onboard clustering or NovaSeq Standard
    final var isJoined =
        run.getChemistry() == IlluminaChemistry.NS_HIGH
            || run.getChemistry() == IlluminaChemistry.NS_MID
            || run.getWorkflowType() != null
                && RunScannerPluginType.isWorkflowTypeJoined(run.getWorkflowType());
    return RunScannerPluginType.getFlowcellLayout(run.getLaneCount(), isJoined);
  }

  /**
   * Plugin only serves the latest analysis attempt
   *
   * @param pipelineRuns the pipeline run attempts for a run
   */
  private static Optional<PipelineRun> latestPipelineRun(List<PipelineRun> pipelineRuns) {
    if (pipelineRuns.isEmpty()) {
      return Optional.empty();
    }
    pipelineRuns.sort(Comparator.comparingInt(PipelineRun::getAttempt));
    return Optional.of(pipelineRuns.get(pipelineRuns.size() - 1));
  }

  private Instant lastUpdate = Instant.EPOCH;
  private final ProgressiveRequestDto request = new ProgressiveRequestDto();
  private final Map<String, RunInformation> runCache = new ConcurrentHashMap<>();
  private PurgeState runCachePurge = PurgeState.FRESH;
  private final Semaphore updateLock = new Semaphore(1);
  private Optional<String> url = Optional.empty();
  private Optional<Integer> timeout = Optional.empty();

  public RunScannerClient(Path fileName, String instanceName) {
    super(fileName, instanceName, MAPPER, Configuration.class);
  }

  @Override
  public void configuration(SectionRenderer renderer) {
    renderer.line("Filename", fileName().toString());
    url.ifPresent(u -> renderer.link("URL", u, u));
  }

  @ShesmuMethod(description = "Get the started time for a run")
  public Instant start_time(@ShesmuParameter(description = "name of run") String run) {
    try {
      Optional<RunInformation> theRun = getRun(run);
      return theRun.map(RunInformation::startTime).orElse(null);
    } catch (InitialCachePopulationException e) {
      return null;
    }
  }

  @ShesmuMethod(description = "Get the bclconvert files for an ius")
  public Optional<JsonNode> dragen_bclconvert(
      @ShesmuParameter(description = "name of run") String run,
      @ShesmuParameter(description = "lane") long lane,
      @ShesmuParameter(description = "barcode, formatted like AAAAAAAA-TTTTTTTT") String barcode) {
    try {
      // Get the analysis for this run. If there is no run, or no analysis for this run, return
      Optional<RunInformation> theRun = getRun(run);
      if (theRun.isEmpty()) return Optional.empty();
      RunInformation runInfo = theRun.get();
      if (runInfo.pipelineRun().isEmpty()) return Optional.empty();

      DragenPipelineRun dragenPipelineRun = (DragenPipelineRun) runInfo.pipelineRun().get();
      DragenWorkflowRun bclConvert = dragenPipelineRun.get("BCLConvert");
      if (bclConvert != null) {
        String[] barcodes = barcode.split("-");

        if (barcodes.length == 1) {
          for (DragenAnalysisUnit unit : bclConvert.getAnalysisOutputs()) {
            if (unit.getLane() == lane && unit.getIndex1().equals(barcodes[0])) {
              // Ensure looking for only 1 barcode doesn't just get the first partial match
              if (unit.getIndex2() != null) continue;
              return Optional.ofNullable(MAPPER.valueToTree(unit.getFiles()));
            }
          }

        } else if (barcodes.length == 2) {
          for (DragenAnalysisUnit unit : bclConvert.getAnalysisOutputs()) {
            if (unit.getLane() == lane
                && unit.getIndex1().equals(barcodes[0])
                && unit.getIndex2().equals(barcodes[1])) {
              return Optional.ofNullable(MAPPER.valueToTree(unit.getFiles()));
            }
          }
        }
      }
      return Optional.empty();
    } catch (ClassCastException | InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  @ShesmuMethod(
      description =
          "Get the analysis files for a barcode of an Ultima run and the software used by the workflow, as detected by the Run Scanner defined in {file}. Returns an object with \"files\" (the analysis files) and \"software\" (software versions and recipes, e.g. sampleDbVersion, pegasusVersion, photometryVersion, sequencingRecipe, analysisRecipe, analysisVersion, model; a value is null if the instrument reported it as null).")
  public Optional<JsonNode> ultima_workflowfiles(
      @ShesmuParameter(description = "name of run") String run,
      @ShesmuParameter(description = "barcode, formatted like ATCGATCGATCGATCG") String barcode,
      @ShesmuParameter(description = "workflow name, one of: CRAMGeneration, EmSeq")
          String workflow) {
    try {
      return findUltimaWorkflowRun(run, workflow)
          .flatMap(
              workflowRun ->
                  findAnalysisUnit(workflowRun, barcode)
                      .map(
                          unit -> {
                            final ObjectNode result = MAPPER.createObjectNode();
                            result.set("files", MAPPER.valueToTree(unit.getFiles()));
                            result.set("software", MAPPER.valueToTree(workflowRun.getSoftware()));
                            return result;
                          }));
    } catch (InitialCachePopulationException | JacksonException e) {
      return Optional.empty();
    }
  }

  @ShesmuMethod(
      description =
          "Get the read count of the CRAM file produced by the Ultima CRAMGeneration workflow for a barcode, as detected by the Run Scanner defined in {file}. Empty if there is no CRAM file or its read count is not known.")
  public Optional<Long> ultima_cram_read_count(
      @ShesmuParameter(description = "name of run") String run,
      @ShesmuParameter(description = "barcode, formatted like ATCGATCGATCGATCG") String barcode) {
    try {
      return findUltimaAnalysisUnit(run, barcode, "CRAMGeneration")
          .flatMap(
              unit -> {
                final List<CramAnalysisFile> crams =
                    unit.getFiles().stream()
                        .filter(CramAnalysisFile.class::isInstance)
                        .map(CramAnalysisFile.class::cast)
                        .toList();
                // Refuse to guess if a barcode somehow has several CRAMs
                return crams.size() == 1
                    ? Optional.ofNullable(crams.get(0).getReadCount())
                    : Optional.empty();
              });
    } catch (InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  /**
   * Find the analysis output for a barcode in the latest pipeline run of an Ultima run
   *
   * <p>Empty if there is no such run, it has no analysis yet, or it is not an Ultima run.
   */
  private Optional<UltimaAnalysisUnit> findUltimaAnalysisUnit(
      String run, String barcode, String workflow) {
    return findUltimaWorkflowRun(run, workflow)
        .flatMap(workflowRun -> findAnalysisUnit(workflowRun, barcode));
  }

  private static Optional<UltimaAnalysisUnit> findAnalysisUnit(
      UltimaWorkflowRun workflowRun, String barcode) {
    return workflowRun.getAnalysisOutputs().stream()
        .filter(unit -> barcode.equals(unit.getBarcode()))
        .findFirst();
  }

  /**
   * Find a workflow in the latest pipeline run of an Ultima run
   *
   * <p>Empty if there is no such run, it has no analysis yet, it is not an Ultima run, or it has no
   * such workflow.
   */
  private Optional<UltimaWorkflowRun> findUltimaWorkflowRun(String run, String workflow) {
    final Optional<PipelineRun> pipelineRun = getRun(run).flatMap(RunInformation::pipelineRun);
    if (pipelineRun.isEmpty() || !(pipelineRun.get() instanceof UltimaPipelineRun ultimaRun)) {
      return Optional.empty();
    }
    return Optional.ofNullable(ultimaRun.get(workflow));
  }

  @ShesmuMethod(
      description =
          "Get the current scored cycle detected by the Run Scanner defined in {file} for an Illumina run.")
  public Optional<Long> cycle(@ShesmuParameter(description = "name of run") String runName) {
    try {
      return getRun(runName).flatMap(RunInformation::cycle);
    } catch (InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  @ShesmuMethod(
      description =
          "Get the serial number of the flowcell detected by the Run Scanner defined in {file}.")
  public Optional<String> flowcell(@ShesmuParameter(description = "name of run") String runName) {
    try {
      return getRun(runName).map(RunInformation::serialNumber);
    } catch (InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  @ShesmuMethod(
      description =
          "Get the lane splitting/merging layout of the flowcell detected by the Run Scanner defined in {file}.")
  public Set<Set<Long>> flowcell_geometry(
      @ShesmuParameter(description = "name of run") String runName) {
    try {
      return getRun(runName).map(RunInformation::geometry).orElse(Set.of());
    } catch (InitialCachePopulationException e) {
      return Set.of();
    }
  }

  private Optional<RunInformation> getRun(String runName) {
    final var now = Instant.now();
    final var url = this.url;
    if (url.isPresent() && updateLock.tryAcquire()) {
      try (final var ignored = refillTime.start(fileName().toString())) {
        if (Duration.between(lastUpdate, now).getSeconds() > 600) {
          if (runCachePurge == PurgeState.STALE) {
            runCache.entrySet().removeIf(e -> e.getValue().epoch != request.getEpoch());
            runCachePurge = PurgeState.FRESH;
          }
          if (runCachePurge == PurgeState.JUST_STALE) {
            runCachePurge = PurgeState.WAITING_FOR_SYNC;
          }
          var isMoreAvailable = true;
          var noUpdates = true;
          while (isMoreAvailable) {
            final var response =
                HTTP_CLIENT
                    .send(
                        HttpRequest.newBuilder(
                                URI.create(String.format("%s/runs/progressive", url.get())))
                            .POST(BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(request)))
                            .timeout(Duration.ofMinutes(timeout.get()))
                            .header("Content-type", "application/json")
                            .build(),
                        new JsonBodyHandler<>(MAPPER, ProgressiveResponseDto.class))
                    .body()
                    .get();
            isMoreAvailable = response.isMoreAvailable();
            if (request.getEpoch() != response.getEpoch()) {
              runCachePurge = PurgeState.JUST_STALE;
            }
            request.setEpoch(response.getEpoch());
            request.setToken(response.getToken());
            noUpdates &= response.getUpdates().isEmpty();
            for (final var run : response.getUpdates()) {
              runCache.put(run.getRunAlias(), new RunInformation(run, response.getEpoch()));
            }
          }
          if (noUpdates && runCachePurge == PurgeState.WAITING_FOR_SYNC) {
            runCachePurge = PurgeState.STALE;
          }
          lastUpdate = now;
          fetchOk.labels(fileName().toString()).set(1);
        }
      } catch (Exception e) {
        e.printStackTrace();
        fetchOk.labels(fileName().toString()).set(0);
      } finally {
        updateLock.release();
      }
    }
    return Optional.ofNullable(runCache.get(runName));
  }

  @ShesmuMethod(
      description = "Get the number of lanes detected by the Run Scanner defined in {file}.")
  public Optional<Long> lane_count(@ShesmuParameter(description = "name of run") String runName) {
    try {
      return getRun(runName).map(RunInformation::lanes);
    } catch (InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  @ShesmuMethod(
      description = "Get the number of reads detected by the Run Scanner defined in {file}.")
  public Optional<Long> read_ends(@ShesmuParameter(description = "name of run") String runName) {
    try {
      return getRun(runName).flatMap(RunInformation::readEnds);
    } catch (InitialCachePopulationException e) {
      return Optional.empty();
    }
  }

  @Override
  protected Optional<Integer> update(Configuration value) {
    url = Optional.ofNullable(value.getUrl());
    timeout = Optional.of(value.getTimeout());
    return Optional.empty();
  }
}
