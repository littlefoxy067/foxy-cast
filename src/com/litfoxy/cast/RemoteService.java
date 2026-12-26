package com.litfoxy.cast;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Phone-side remote control: TV remote/keyboard/mouse and the phone
 * touchpad ask this service to tap/swipe/type on the phone.
 * The user must enable it once in Settings > Accessibility > FoxyCast.
 * Video/audio sharing works without it; only remote input needs it.
 */
public class RemoteService extends AccessibilityService {
    static volatile RemoteService instance;

    @Override protected void onServiceConnected() { instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}
    @Override public void onInterrupt() {}
    @Override public boolean onUnbind(android.content.Intent i) {
        if (instance == this) instance = null;
        return super.onUnbind(i);
    }
    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    static boolean enabled() { return instance != null; }

    private boolean gesture(Path path, long durationMs) {
        try {
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build();
            return dispatchGesture(g, null, null);
        } catch (Throwable t) { return false; }
    }
    static boolean tap(int x, int y) {
        RemoteService s = instance; if (s == null) return false;
        Path p = new Path(); p.moveTo(x, y);
        return s.gesture(p, 60);
    }
    static boolean swipe(int x1, int y1, int x2, int y2, long ms) {
        RemoteService s = instance; if (s == null) return false;
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        return s.gesture(p, Math.max(80, ms));
    }
    static boolean global(int action) {
        RemoteService s = instance; if (s == null) return false;
        try { return s.performGlobalAction(action); } catch (Throwable t) { return false; }
    }
    static boolean back() { return global(GLOBAL_ACTION_BACK); }
    static boolean home() { return global(GLOBAL_ACTION_HOME); }
    static boolean recents() { return global(GLOBAL_ACTION_RECENTS); }

    /** Type into the focused editable field (TV keyboard -> phone). */
    static boolean typeText(String text) {
        RemoteService s = instance; if (s == null || text == null) return false;
        try {
            AccessibilityNodeInfo node = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null || !node.isEditable()) return false;
            CharSequence cur = node.getText();
            String base = cur == null ? "" : cur.toString();
            // Hint text shows as text on some apps when empty; selection
            // APIs are unreliable there, so append is best-effort.
            String next = base + text;
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
            boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            if (ok) {
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length());
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length());
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            }
            return ok;
        } catch (Throwable t) { return false; }
    }
    static boolean deleteChar() {
        RemoteService s = instance; if (s == null) return false;
        try {
            AccessibilityNodeInfo node = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null || !node.isEditable()) return false;
            CharSequence cur = node.getText();
            if (cur == null || cur.length() == 0) return true;
            String next = cur.subSequence(0, cur.length() - 1).toString();
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        } catch (Throwable t) { return false; }
    }
    static boolean enter() {
        RemoteService s = instance; if (s == null) return false;
        try {
            AccessibilityNodeInfo node = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node != null && Build.VERSION.SDK_INT >= 30) {
                try {
                    if (node.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()))
                        return true;
                } catch (Throwable ignored) {}
            }
            return node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable t) { return false; }
    }
}
