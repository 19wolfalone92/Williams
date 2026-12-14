package org.junit;
public class Assert {
 public static void assertEquals(Object expected,Object actual) { if(!java.util.Objects.equals(expected,actual))throw new AssertionError("not equal"); }
 public static void assertTrue(boolean b){if(!b)throw new AssertionError("expected true");}
 public static void assertFalse(boolean b){if(b)throw new AssertionError("expected false");}
}
