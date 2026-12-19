package io.nekohasekai.libbox;
public interface TunOptions {
  int getMTU();
  boolean getAutoRoute();
  boolean getStrictRoute();
  StringIterator getDNSServerAddress();
  String getDNSMode();
}
