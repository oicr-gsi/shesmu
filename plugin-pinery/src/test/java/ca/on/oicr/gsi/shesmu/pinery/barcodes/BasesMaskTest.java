package ca.on.oicr.gsi.shesmu.pinery.barcodes;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * @author mlaszloffy
 */
public class BasesMaskTest {

  @Test
  public void testPairedEndSingleBarcodeParsing() {
    Assertions.assertEquals(BasesMask.fromString("y1n1,i1n1,y1n1").toString(), "y1n1,i1n1,y1n1");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i1n1,y*n0").toString(), "y*,i1n1,y*");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i6n0,y*n0").toString(), "y*,i6,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n*,y*").toString(), "y*,i6n*,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n2,y*").toString(), "y*,i6n2,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6,y*").toString(), "y*,i6,y*");
  }

  @Test
  public void testPairedEndDualBarcodeParsing() {
    Assertions.assertEquals(
        BasesMask.fromString("y1n1,i1n1,i1n1,y1n1").toString(), "y1n1,i1n1,i1n1,y1n1");
    Assertions.assertEquals(
        BasesMask.fromString("y*n0,i1n1,i1n1,y*n0").toString(), "y*,i1n1,i1n1,y*");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i6n0,i6n0,y*n0").toString(), "y*,i6,i6,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n*,i6n*,y*").toString(), "y*,i6n*,i6n*,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n2,i6n2,y*").toString(), "y*,i6n2,i6n2,y*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6,i6,y*").toString(), "y*,i6,i6,y*");
  }

  @Test
  public void testSingleEndSingleBarcodeParsing() {
    Assertions.assertEquals(BasesMask.fromString("y1n1,i1n1").toString(), "y1n1,i1n1");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i1n1").toString(), "y*,i1n1");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i6n0").toString(), "y*,i6");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n*").toString(), "y*,i6n*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n2").toString(), "y*,i6n2");
    Assertions.assertEquals(BasesMask.fromString("y*,i6").toString(), "y*,i6");
    Assertions.assertEquals(BasesMask.fromString("y*").toString(), "y*");
    Assertions.assertEquals(BasesMask.fromString("y51").toString(), "y51");
  }

  @Test
  public void testSingleEndDualBarcodeParsing() {
    Assertions.assertEquals(BasesMask.fromString("y1n1,i1n1,i1n1").toString(), "y1n1,i1n1,i1n1");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i1n1,i1n1").toString(), "y*,i1n1,i1n1");
    Assertions.assertEquals(BasesMask.fromString("y*n0,i6n0,i6n0").toString(), "y*,i6,i6");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n*,i6n*").toString(), "y*,i6n*,i6n*");
    Assertions.assertEquals(BasesMask.fromString("y*,i6n2,i6n2").toString(), "y*,i6n2,i6n2");
  }

  @Test
  public void testIndexFirstNotEqualToReadFirst() {
    Assertions.assertNotEquals(
        BasesMask.fromString("y151,I8,I8,y151"), BasesMask.fromString("I8,I8,y151,y151"));
    Assertions.assertNotEquals(
        BasesMask.fromString("y*n1,i6n2,i6n2,y*n1"), BasesMask.fromString("i6n2,i6n2,y*n1,y*n1"));
  }

  private static void assertFields(
      BasesMask mask,
      Integer readOneInclude,
      Integer readOneIgnore,
      Integer indexOneInclude,
      Integer indexOneIgnore,
      Integer indexTwoInclude,
      Integer indexTwoIgnore,
      Integer readTwoInclude,
      Integer readTwoIgnore) {
    Assertions.assertNotNull(mask);
    Assertions.assertEquals(readOneInclude, mask.getReadOneIncludeLength());
    Assertions.assertEquals(readOneIgnore, mask.getReadOneIgnoreLength());
    Assertions.assertEquals(indexOneInclude, mask.getIndexOneIncludeLength());
    Assertions.assertEquals(indexOneIgnore, mask.getIndexOneIgnoreLength());
    Assertions.assertEquals(indexTwoInclude, mask.getIndexTwoIncludeLength());
    Assertions.assertEquals(indexTwoIgnore, mask.getIndexTwoIgnoreLength());
    Assertions.assertEquals(readTwoInclude, mask.getReadTwoIncludeLength());
    Assertions.assertEquals(readTwoIgnore, mask.getReadTwoIgnoreLength());
  }

  @Test
  public void testIndexFirstParsingFields() {
    // Paired-end, dual index
    assertFields(BasesMask.fromString("I8,I8,y151,y151"), 151, null, 8, null, 8, null, 151, null);
    // Paired-end, single index
    assertFields(BasesMask.fromString("i8,y151,y151"), 151, null, 8, null, null, null, 151, null);
    // Single-end, dual index
    assertFields(BasesMask.fromString("i8,i8,y151"), 151, null, 8, null, 8, null, null, null);
    // Ignored cycles and wildcards
    assertFields(
        BasesMask.fromString("i6n2,i6n*,y*n1,y*n1"),
        Integer.MAX_VALUE,
        1,
        6,
        2,
        6,
        Integer.MAX_VALUE,
        Integer.MAX_VALUE,
        1);
    // Index reads with no sequence read are not a valid mask
    Assertions.assertNull(BasesMask.fromString("i8,i8"));
  }

  @Test
  public void testIndexFirstToString() {
    Assertions.assertEquals("i8,i8,y151,y151", BasesMask.fromString("I8,I8,y151,y151").toString());
    Assertions.assertEquals("i8,y151,y151", BasesMask.fromString("i8,y151,y151").toString());
    Assertions.assertEquals("i8,i8,y151", BasesMask.fromString("i8,i8,y151").toString());
    Assertions.assertEquals(
        "i6n2,i6n*,y*n1,y*n1", BasesMask.fromString("i6n2,i6n*,y*n1,y*n1").toString());
    Assertions.assertEquals("i6,i6,y*,y*", BasesMask.fromString("i6n0,i6n0,y*n0,y*n0").toString());
  }

  @Test
  public void testIndexFirstTrimmedBasesMask() {
    // The per-barcode mask from the barcodes grouper keeps the run's read order
    Assertions.assertEquals(
        "i8n*,i8n*,y151,y151",
        BarcodeAndBasesMask.calculateBasesMask(
                Barcode.fromString("AAAAAAAA-CCCCCCCC"), BasesMask.fromString("I10,I10,y151,y151"))
            .toString());
    Assertions.assertEquals(
        "n*,n*,y151,y151",
        BarcodeAndBasesMask.calculateBasesMask(
                Barcode.fromString("NoIndex"), BasesMask.fromString("I10,I10,y151,y151"))
            .toString());
  }
}
