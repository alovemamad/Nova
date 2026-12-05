package io.nekohasekai.libbox;
public interface PlatformInterface {
  LocalDNSTransport localDNSTransport();
  boolean usePlatformAutoDetectInterfaceControl();
  void autoDetectInterfaceControl(int fd) throws Exception;
  int openTun(TunOptions options) throws Exception;
  void writeLog(String message);
  boolean useProcFS();
  int findConnectionOwner(int ipProtocol, String sourceAddress, int sourcePort, String destinationAddress, int destinationPort) throws Exception;
  String packageNameByUid(int uid) throws Exception;
  int uidByPackageName(String packageName) throws Exception;
  void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) throws Exception;
  void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) throws Exception;
  NetworkInterfaceIterator getInterfaces() throws Exception;
  boolean underNetworkExtension();
  boolean includeAllNetworks();
  WIFIState readWIFIState();
  StringIterator systemCertificates();
  void clearDNSCache();
  void sendNotification(Notification notification) throws Exception;
}
