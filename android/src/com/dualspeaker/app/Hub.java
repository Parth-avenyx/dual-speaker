package com.dualspeaker.app;

/** Shared status line between the room service and the screen. */
public class Hub {

    public interface Listener { void status(String s, boolean running); }

    private static Listener listener;
    private static String last = "";
    private static boolean lastRunning;

    public static synchronized void setListener(Listener l) {
        listener = l;
        if (l != null) l.status(last, lastRunning);
    }

    public static synchronized void post(String s, boolean running) {
        last = s;
        lastRunning = running;
        if (listener != null) listener.status(s, running);
    }
}
