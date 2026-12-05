package io.nekohasekai.libbox;
public final class Libbox {
  private Libbox() {}
  public static final int InterfaceTypeWIFI = 0, InterfaceTypeCellular = 1, InterfaceTypeEthernet = 2, InterfaceTypeOther = 3;
  public static void setup(SetupOptions o) throws Exception { throw new UnsupportedOperationException("stub"); }
  public static void checkConfig(String c) throws Exception { throw new UnsupportedOperationException("stub"); }
  public static BoxService newService(String c, PlatformInterface p) throws Exception { throw new UnsupportedOperationException("stub"); }
  public static String version() { throw new UnsupportedOperationException("stub"); }
}
