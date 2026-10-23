package dev.vhyng.virtualengine.host;

interface IGuestSession {
    String claim(int slotId, long generation, IBinder client);
    void stopping(int slotId, long generation, int pid);
    void abandon(int slotId, long generation);
}
