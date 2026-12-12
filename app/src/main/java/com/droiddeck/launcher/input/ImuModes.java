package com.droiddeck.launcher.input;

final class ImuModes {
    private ImuModes() {}

    // Steam Deck / Steam Controller SETTING_IMU_MODE bitmask (0x08 = raw accel, 0x10 = raw gyro).
    static final int ACCEL_BIT = 0x08;
    static final int GYRO_BIT = 0x10;

    static final class Request {
        static final Request NONE = new Request(0, false);

        final int mode;
        final boolean remoteWanted;

        Request(int mode, boolean remoteWanted) {
            this.mode = mode;
            this.remoteWanted = remoteWanted;
        }
    }

    // Steam and its Remote Play client each keep their own mode word, with the top bit set once written. Motion is
    // read while either process wants it, and a word that has not been set leaves the choice to the other one.
    // -1 means neither has set a mode yet.
    static int combine(int steam, int remote, boolean remoteRunning) {
        boolean remoteSet = remote < 0 && remoteRunning;
        if (steam >= 0 && !remoteSet) return -1;
        return ((steam < 0 ? steam : 0) | (remoteSet ? remote : 0)) & 0xffff;
    }

    static Request inspect(int steam, int remote, boolean remoteRunning) {
        int combined = combine(steam, remote, remoteRunning);
        boolean remoteWanted = remote < 0 && remoteRunning && (remote & 0xffff) != 0;
        return new Request(combined, remoteWanted);
    }
}
