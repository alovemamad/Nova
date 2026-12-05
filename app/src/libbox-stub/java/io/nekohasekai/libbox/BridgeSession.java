package io.nekohasekai.libbox;

public interface BridgeSession {
  int fileDescriptor();
  String name();
  boolean inet6Active();
  void setEgress(String interfaceName) throws Exception;
  void close() throws Exception;
}
