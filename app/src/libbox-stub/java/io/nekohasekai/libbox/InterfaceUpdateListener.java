package io.nekohasekai.libbox;
public interface InterfaceUpdateListener {
  void updateDefaultInterface(String interfaceName, int interfaceIndex, boolean isExpensive, boolean isConstrained);
  void updateNetworkPath(String networkPath);
}
