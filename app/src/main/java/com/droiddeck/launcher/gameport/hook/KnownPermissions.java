package com.droiddeck.launcher.gameport.hook;

/**
 * The answer the system would give to a request for permissions, when it is already known without asking the player: every permission asked is either
 * already granted, or not declared in the game's manifest (the system refuses those without asking anything). One permission that is declared and not
 * granted yet needs the player's answer, and then nothing is known.
 *
 * Plain Java, so it can be tested on a computer.
 */
final class KnownPermissions {
    /** The values of android.content.pm.PackageManager.PERMISSION_GRANTED and PERMISSION_DENIED. */
    static final int GRANTED = 0;
    static final int DENIED = -1;

    /** What the game's manifest and the system say of one permission. */
    interface State {
        boolean declared(String permission);

        boolean granted(String permission);
    }

    private KnownPermissions() {}

    /** One result per permission asked, in the same order, or null when the player has something to answer (or the request is not a usual one). */
    static int[] answers(String[] asked, State state) {
        if (asked == null || asked.length == 0 || state == null) return null;
        int[] results = new int[asked.length];
        for (int i = 0; i < asked.length; i++) {
            String permission = asked[i];
            if (permission == null || permission.isEmpty()) return null;
            if (!state.declared(permission)) results[i] = DENIED;
            else if (state.granted(permission)) results[i] = GRANTED;
            else return null;
        }
        return results;
    }
}
