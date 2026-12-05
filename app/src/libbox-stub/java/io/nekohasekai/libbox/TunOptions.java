package io.nekohasekai.libbox;

public interface TunOptions {
  StringBox getDNSMode();
  StringIterator getDNSServerAddress() throws Exception;
  int getMTU();
  boolean getAutoRoute();
  boolean getStrictRoute();
}
