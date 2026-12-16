package com.example.micinject;

interface IMicService {
    // Required by Shizuku UserService
    void destroy() = 16777114;

    String enable() = 1;
    String play(in ParcelFileDescriptor fd, boolean loop) = 2;
    void stop() = 3;
    void setVolume(float volume) = 4;
    void disable() = 5;
    String playPath(String path, boolean loop) = 6;
    String diag() = 7;
    boolean isPlaying() = 8;

    // Low-latency playback
    String playKeyed(String key, in ParcelFileDescriptor fd, boolean loop) = 9;
    String preload(String key, in ParcelFileDescriptor fd) = 10;
    void clearCache() = 11;
    boolean playCached(String key, boolean loop) = 12;
}
