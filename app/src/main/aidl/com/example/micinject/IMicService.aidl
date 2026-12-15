package com.example.micinject;

interface IMicService {
    // Required by Shizuku UserService
    void destroy() = 16777114;

    // Each returns "" on success, otherwise an error message
    String enable();
    String play(in ParcelFileDescriptor fd, boolean loop);
    void stop();
    void setVolume(float volume);
    void disable();
}
