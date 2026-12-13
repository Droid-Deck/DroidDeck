package com.droiddeck.launcher.gameport.hook;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;

/**
 * Puts aside the shader caches of an Unreal game when they can no longer be trusted. The engine keeps the programs it compiled for the device in two folders of the game's files
 * ({@code RHICache} and {@code VulkanProgramBinaryCache}) so that the next start does not compile them again. A cache that is stale or half written (a run that crashed while writing
 * it) makes the driver refuse programs, and a game then dies at loading with a null program. The engine builds the caches again from nothing, which only costs a longer start.
 *
 * A cache is put aside, never deleted: it is renamed {@code <name>.bak}, one copy kept, so that a doubt about the cause can still be checked. It is put aside when the game
 * crashed in its graphics threads on the run before, when the game was updated, and when the player asks for it. Saves and settings are not in these folders.
 */
final class GraphicsCache {
    private GraphicsCache() {}

    static final String[] FOLDERS = {"RHICache", "VulkanProgramBinaryCache"};
    static final String ASIDE = ".bak";
    private static final java.util.regex.Pattern THREAD = java.util.regex.Pattern.compile("in tid \\d+ \\(([^)]*)\\)");

    /** Renames each cache folder that exists to {@code <name>.bak}, replacing the copy kept before. Returns how many were put aside. */
    static int putAside(File externalFiles) {
        int moved = 0;
        for (String name : FOLDERS) {
            File cache = new File(externalFiles, name);
            if (!cache.exists()) continue;
            File kept = new File(externalFiles, name + ASIDE);
            if (kept.exists() && !deleteTree(kept)) continue;
            if (cache.renameTo(kept)) moved++;
        }
        return moved;
    }

    /** True when at least one cache folder is there. */
    static boolean present(File externalFiles) {
        for (String name : FOLDERS) if (new File(externalFiles, name).exists()) return true;
        return false;
    }

    /**
     * Puts the caches aside when the game is not the build [marker] remembers (an update, or a game that has not run since this was written), then remembers it. When the caches cannot
     * be put aside the marker is left as it was, so the next start tries again. Returns how many were put aside.
     */
    static int refreshForBuild(File externalFiles, File marker, String build) {
        if (build.equals(read(marker))) return 0;
        int moved = putAside(externalFiles);
        if (present(externalFiles)) return moved;
        write(marker, build);
        return moved;
    }

    /** The thread names of the engine that draw: a crash in one of them, in the driver, is the one a bad cache gives. */
    static boolean isGraphicsCrash(String logLine) {
        if (logLine == null || !logLine.contains("Fatal signal ")) return false;
        java.util.regex.Matcher match = THREAD.matcher(logLine);
        if (!match.find()) return false;
        // Only the name of the crashing thread counts: the process name that ends the line is the end of a package name.
        String thread = match.group(1);
        return thread.contains("RHI") || thread.contains("Render");
    }

    /** Remembers that the run crashed in its graphics threads. */
    static void noteCrash(File marker) {
        write(marker, "crashed");
    }

    /** True once when the run before crashed in its graphics threads: the caches are put aside and the note is removed. */
    static boolean takeCrash(File externalFiles, File marker) {
        if (!marker.exists()) return false;
        putAside(externalFiles);
        return marker.delete() || !marker.exists();
    }

    private static String read(File file) {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line = reader.readLine();
            return line == null ? null : line.trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static void write(File file, String text) {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(text);
        } catch (IOException e) {
            // Without a note the caches are put aside again at the next start: the engine builds them again, which only costs a longer start.
        }
    }

    private static boolean deleteTree(File file) {
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        return file.delete() || !file.exists();
    }
}
