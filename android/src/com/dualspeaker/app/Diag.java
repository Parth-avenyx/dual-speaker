package com.dualspeaker.app;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Small in-memory log the user can copy and paste to us ("Copy report"). */
final class Diag {
    private static final ArrayDeque<String> lines = new ArrayDeque<String>();
    private static final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    static synchronized void log(String s) {
        lines.addLast(fmt.format(new Date()) + " " + s);
        while (lines.size() > 60) lines.removeFirst();
    }

    static synchronized String dump() {
        StringBuilder b = new StringBuilder();
        for (String l : lines) b.append(l).append('\n');
        return b.toString();
    }

    private Diag() { }
}
