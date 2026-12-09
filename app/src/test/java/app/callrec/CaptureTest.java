package app.callrec;

import android.media.AudioManager;
import org.junit.Test;
import static org.junit.Assert.*;

public class CaptureTest {
    @Test public void stereoKeepsQuietSpeechAudibleAlongsideLoudChannel() {
        short[] quiet = new short[960];
        short[] loud = new short[960];
        tone(quiet, 700);
        tone(loud, 30000);
        for (int quietChannel = 0; quietChannel < 2; quietChannel++) {
            SpeechLeveler left = new SpeechLeveler();
            SpeechLeveler right = new SpeechLeveler();
            short[] stereo = new short[quiet.length * 2];
            for (int frame = 0; frame < 50; frame++) {
                for (int i = 0; i < quiet.length; i++) {
                    stereo[2 * i + quietChannel] = quiet[i];
                    stereo[2 * i + 1 - quietChannel] = loud[i];
                }
                left.processChannel(stereo, quiet.length, 48000, 0, 2);
                right.processChannel(stereo, quiet.length, 48000, 1, 2);
            }
            int quietPeak = 0;
            for (int i = 0; i < quiet.length; i++) {
                assertEquals(loud[i], stereo[2 * i + 1 - quietChannel]);
                quietPeak = Math.max(quietPeak, Math.abs((int)stereo[2 * i + quietChannel]));
            }
            assertTrue(quietPeak >= 2600 && quietPeak <= 2801);
        }
    }
    @Test public void lineRequiresFreshEvidenceThenStaysActiveUntilHangup() {
        CallTrigger t = new CallTrigger();
        t.noteLineCall(100);
        assertFalse(t.isRequestedCall(101));
        t.observe(false, AudioManager.MODE_IN_COMMUNICATION);
        assertTrue(t.isRequestedCall(102));
        assertTrue(t.isRequestedCall(100_000));
        t.observe(false, AudioManager.MODE_NORMAL);
        t.observe(false, AudioManager.MODE_IN_COMMUNICATION);
        assertFalse(t.isRequestedCall(100_100));
        t.noteLineCall(100_101);
        assertTrue(t.isRequestedCall(100_102));
    }

    @Test public void expiredLineNotificationDoesNotStartUnrelatedVoip() {
        CallTrigger t = new CallTrigger();
        t.noteLineCall(5);
        t.observe(false, AudioManager.MODE_IN_COMMUNICATION);
        assertFalse(t.isRequestedCall(46_000));
        t.observe(true, AudioManager.MODE_IN_CALL);
        assertTrue(t.isRequestedCall(46_001));
    }

    @Test public void phoneAndVoipBeginWithoutAnyInteraction() {
        for (int mode : new int[]{AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION}) {
            CallTrigger t = new CallTrigger();
            assertFalse(t.begin(true, false, 0));
            assertTrue(t.observe(false, mode));
            assertTrue(t.begin(true, false, 1));
            assertFalse(t.observe(false, mode));
            assertFalse(t.begin(true, true, 2));
            assertTrue(t.observe(false, AudioManager.MODE_NORMAL));
            assertFalse(t.begin(true, false, 3));
            assertTrue(t.observe(false, mode));
            assertTrue(t.begin(true, false, 4));
        }
    }

    @Test public void phoneCallbackCoversMissingAudioEvent() {
        CallTrigger t = new CallTrigger();
        assertTrue(t.observe(true, AudioManager.MODE_NORMAL));
        assertEquals(AudioManager.MODE_IN_CALL, t.mode);
        assertFalse(t.begin(false, false, 0));
        assertTrue(t.begin(true, false, 1));
        assertFalse(t.observe(true, AudioManager.MODE_IN_CALL));
    }

    @Test public void failureRetriesThenStopsAndLateCompletionCannotBlockNextCall() {
        CallTrigger t = new CallTrigger();
        t.observe(false, AudioManager.MODE_IN_COMMUNICATION);
        long token = t.session;
        for (int i = 0; i < 3; i++) {
            long time = 1100L * i;
            assertTrue(t.begin(true, false, time));
            t.finished(token, time);
            assertFalse(t.begin(true, false, time + 999));
        }
        assertFalse(t.begin(true, false, 4000));
        t.observe(false, AudioManager.MODE_NORMAL);
        t.observe(false, AudioManager.MODE_IN_COMMUNICATION);
        t.finished(token, 9000);
        assertTrue(t.begin(true, false, 4100));
    }

    @Test public void quietSpeechGainsVolumeWithoutClippingLoudTurn() {
        SpeechLeveler leveler = new SpeechLeveler();
        int rate = 48000;
        short[] frame = new short[960];
        for (int i = 0; i < 50; i++) {
            tone(frame, 700);
            leveler.process(frame, frame.length, rate);
        }
        int quiet = peak(frame);
        assertTrue(quiet >= 2600 && quiet <= 2801);
        tone(frame, 30000);
        leveler.process(frame, frame.length, rate);
        assertEquals(30000, peak(frame));
        java.util.Arrays.fill(frame, (short)0);
        leveler.process(frame, frame.length, rate);
        assertEquals(0, peak(frame));
    }

    @Test public void stationaryLowNoiseIsNotRaisedAndFullScaleDoesNotWrap() {
        short[] frame = new short[960];
        SpeechLeveler leveler = new SpeechLeveler();
        for (int i = 0; i < 50; i++) {
            tone(frame, 40);
            leveler.process(frame, frame.length, 48000);
        }
        assertEquals(40, peak(frame));
        short[] peaks = {Short.MIN_VALUE, Short.MAX_VALUE};
        leveler.process(peaks, 2, 48000);
        assertArrayEquals(new short[]{Short.MIN_VALUE, Short.MAX_VALUE}, peaks);
    }

    private static void tone(short[] frame, int amplitude) {
        for (int i = 0; i < frame.length; i++)
            frame[i] = (short)Math.round(amplitude * Math.sin(i * Math.PI / 24));
    }

    private static int peak(short[] frame) {
        int peak = 0;
        for (short s : frame) peak = Math.max(peak, Math.abs((int)s));
        return peak;
    }
}
