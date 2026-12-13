package com.droiddeck.launcher.gameport.hook;

import java.io.File;

/**
 * The report files of the OpenXR layer about the game's controllers (xr_controller_tables.txt: every table the game gave; xr_controller_usage.txt: what its controls did),
 * kept in the game's own folder. The run before left its own: they are set apart when the hook starts, before the layer writes this run's, so a run that could not hand
 * its files to GamePort (GamePort stopped, the game frozen) still has them in the report of the next one. Plain Java so it can be tested on a computer.
 */
final class ControllerFiles {
    static final String TABLES = "xr_controller_tables.txt";
    static final String USAGE = "xr_controller_usage.txt";
    static final String PREVIOUS_TABLES = "xr_controller_tables.previous.txt";
    static final String PREVIOUS_USAGE = "xr_controller_usage.previous.txt";
    /** The most of one file that is handed over: the layer writes at most 256 KB of tables and 160 KB of usage. */
    static final int MAX_BYTES = 300_000;

    private ControllerFiles() {}

    /**
     * The files of the run before become the "previous" ones. A file the run before did not write (a process that never opened OpenXR, such as the short one GamePort starts
     * to fetch the saves) leaves the previous one as it was. Never throws.
     */
    static void setPreviousApart(File folder) {
        try {
            if (folder == null) return;
            moveIfThere(new File(folder, TABLES), new File(folder, PREVIOUS_TABLES));
            moveIfThere(new File(folder, USAGE), new File(folder, PREVIOUS_USAGE));
        } catch (Throwable ignored) {
            // A file that cannot be moved stays: the layer removes it when it starts.
        }
    }

    private static void moveIfThere(File from, File to) {
        if (!from.isFile()) return;
        if (to.exists() && !to.delete()) return;
        if (!from.renameTo(to)) from.delete();
    }

    /** [bytes] cut at the last whole line within [max] bytes; null stays null. */
    static byte[] capped(byte[] bytes, int max) {
        if (bytes == null || bytes.length <= max) return bytes;
        int length = max;
        while (length > 0 && bytes[length - 1] != '\n') length--;
        return java.util.Arrays.copyOf(bytes, length);
    }
}
