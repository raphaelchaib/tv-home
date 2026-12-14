package com.mihir.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Opt-in accessibility service. It exists so the MCP tools can read the screen, click a label and
 * type into a focused field — the things a launcher cannot do on its own (an app cannot inject key
 * events). Nothing is collected: the tree is only serialised when an MCP call asks for it.
 *
 * Enabled by the owner (Settings → Accessibility) or over ADB:
 *   settings put secure enabled_accessibility_services com.mihir.tvhome/com.mihir.tvhome.TvAccessibilityService
 *   settings put secure accessibility_enabled 1
 */
public class TvAccessibilityService extends AccessibilityService {

    static volatile TvAccessibilityService instance;

    @Override protected void onServiceConnected() {
        instance = this;
        // Remember that the owner granted this once: the launcher uses it to put the service back
        // if the system drops it (this TV forgets it on force-stop) and never to enable anything
        // the owner did not enable first.
        getSharedPreferences("ai", MODE_PRIVATE).edit().putBoolean("accessibility", true).apply();
    }

    @Override public void onDestroy() { instance = null; super.onDestroy(); }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }


    @Override public void onInterrupt() { }

    /** Visible text/descriptions with bounds; capped so the payload stays small. */
    String observeJson() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return "[]";
            JSONArray out = new JSONArray();
            collect(root, out, 0);
            return out.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    private void collect(AccessibilityNodeInfo n, JSONArray out, int depth) {
        if (n == null || depth > 12 || out.length() >= 80) return;
        try {
            String text = n.getText() != null ? n.getText().toString() : "";
            String desc = n.getContentDescription() != null ? n.getContentDescription().toString() : "";
            if (!text.isEmpty() || !desc.isEmpty()) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                out.put(new JSONObject()
                        .put("text", text)
                        .put("desc", desc)
                        .put("clickable", n.isClickable())
                        .put("bounds", r.left + "," + r.top + "," + r.right + "," + r.bottom));
            }
            for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, depth + 1);
        } catch (Exception ignored) { }
    }

    boolean clickText(String query) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            return clickRecursive(root, query == null ? "" : query.toLowerCase());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean clickRecursive(AccessibilityNodeInfo n, String q) {
        if (n == null) return false;
        try {
            String text = n.getText() != null ? n.getText().toString().toLowerCase() : "";
            String desc = n.getContentDescription() != null
                    ? n.getContentDescription().toString().toLowerCase() : "";
            if (!q.isEmpty() && (text.contains(q) || desc.contains(q))) {
                AccessibilityNodeInfo c = n;
                while (c != null && !c.isClickable()) c = c.getParent();
                if (c != null) return c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                if (clickRecursive(n.getChild(i), q)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    boolean globalAction(String action) {
        int a;
        switch (action == null ? "" : action) {
            case "back": a = GLOBAL_ACTION_BACK; break;
            case "home": a = GLOBAL_ACTION_HOME; break;
            case "recents": a = GLOBAL_ACTION_RECENTS; break;
            case "notifications": a = GLOBAL_ACTION_NOTIFICATIONS; break;
            default: return false;
        }
        return performGlobalAction(a);
    }

    boolean typeText(String text) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null) return false;
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        } catch (Exception e) {
            return false;
        }
    }
}
