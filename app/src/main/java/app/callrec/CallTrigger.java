package app.callrec;

import android.media.AudioManager;

/** Shared by the audio-mode notification, telephony notification and periodic check. */
final class CallTrigger {
    int mode = AudioManager.MODE_NORMAL;
    long session;
    int attempts;
    private long retryAfter;
    private long lineSignalUntil;
    private boolean lineCall;

    void noteLineCall(long now) {
        lineSignalUntil = now + 45_000;
    }

    boolean isRequestedCall(long now) {
        if (mode == AudioManager.MODE_IN_COMMUNICATION && now < lineSignalUntil) lineCall = true;
        return mode == AudioManager.MODE_IN_CALL || (mode == AudioManager.MODE_IN_COMMUNICATION && lineCall);
    }

    boolean observe(boolean offHook, int audioMode) {
        int observed = offHook ? AudioManager.MODE_IN_CALL : audioMode;
        if (observed != AudioManager.MODE_IN_CALL && observed != AudioManager.MODE_IN_COMMUNICATION)
            observed = AudioManager.MODE_NORMAL;
        if (mode == observed) return false;
        if (mode == AudioManager.MODE_IN_COMMUNICATION) lineSignalUntil = 0;
        lineCall = false;
        mode = observed;
        session++;
        attempts = 0;
        retryAfter = 0;
        return true;
    }

    boolean begin(boolean enabled, boolean busy, long now) {
        if (!enabled || busy || mode == AudioManager.MODE_NORMAL || attempts >= 3 || now < retryAfter)
            return false;
        attempts++;
        return true;
    }

    void finished(long token, long now) {
        if (token == session) retryAfter = now + 1000;
    }
}
