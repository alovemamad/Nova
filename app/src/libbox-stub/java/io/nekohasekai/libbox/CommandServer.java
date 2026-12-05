package io.nekohasekai.libbox;

public class CommandServer {
  public void start() throws Exception {}
  public void close() {}
  public void startOrReloadService(String configContent, OverrideOptions options) throws Exception {}
  public void closeService() throws Exception {}
  public void writeMessage(int level, String message) {}
  public void setError(String message) {}
  public boolean needWIFIState() { return false; }
  public boolean needFindProcess() { return false; }
  public void pause() {}
  public void wake() {}
  public void resetNetwork() {}
  public void updateWIFIState() {}
}
