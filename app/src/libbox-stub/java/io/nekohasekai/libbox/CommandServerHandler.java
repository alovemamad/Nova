package io.nekohasekai.libbox;

public interface CommandServerHandler {
  void serviceStop() throws Exception;
  void serviceReload() throws Exception;
  SystemProxyStatus getSystemProxyStatus() throws Exception;
  void setSystemProxyEnabled(boolean enabled) throws Exception;
  void triggerNativeCrash() throws Exception;
  void writeDebugMessage(String message);
  int connectSSHAgent() throws Exception;
}
