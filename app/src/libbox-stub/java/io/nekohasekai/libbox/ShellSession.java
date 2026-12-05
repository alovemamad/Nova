package io.nekohasekai.libbox;

public interface ShellSession {
  int masterFD();
  void resize(int rows, int cols) throws Exception;
  void signal(int signal) throws Exception;
  int waitExit() throws Exception;
  void close() throws Exception;
}
