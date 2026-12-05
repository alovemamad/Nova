package io.nekohasekai.libbox;

public final class Libbox {
  private Libbox() {}

  public static final int InterfaceTypeWIFI = 0;
  public static final int InterfaceTypeCellular = 1;
  public static final int InterfaceTypeEthernet = 2;
  public static final int InterfaceTypeOther = 3;

  public static void setup(SetupOptions options) throws Exception {
    throw new UnsupportedOperationException("stub");
  }

  public static void checkConfig(String configContent) throws Exception {
    throw new UnsupportedOperationException("stub");
  }

  public static CommandServer newCommandServer(
      CommandServerHandler handler,
      PlatformInterface platformInterface
  ) throws Exception {
    throw new UnsupportedOperationException("stub");
  }

  public static String version() {
    throw new UnsupportedOperationException("stub");
  }
}
