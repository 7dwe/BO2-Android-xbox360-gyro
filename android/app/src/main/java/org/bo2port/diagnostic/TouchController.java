// SPDX-License-Identifier: GPL-3.0-only
package org.bo2port.diagnostic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

final class TouchController {
    interface Camera {
        void touch(int action, int pointer, float x, float y, float width, float height);
    }

    static final class Placement {
        final float x, y, scale;

        Placement(float x, float y, float scale) {
            this.x = clamp(x, 0, 1);
            this.y = clamp(y, 0, 1);
            this.scale = clamp(scale, .25f, 3);
        }
    }

    static final class Control {
        final String id, label;
        final int mask, trigger, stick;
        final boolean secondary;
        final float baseRadius;
        String action;
        float normalX, normalY, x, y, radius, scale = 1, opacity = .75f, deadzone = .12f, sensitivity = 1;
        boolean enabled = true, look, dragFire;

        Control(String id, String label, float radius, int mask, int trigger, int stick, boolean secondary) {
            this.id = id;
            this.label = label;
            baseRadius = radius;
            this.mask = mask;
            this.trigger = trigger;
            this.stick = stick;
            this.secondary = secondary;
        }

        Control copy(String id) {
            Control c = new Control(id, label, baseRadius, mask, trigger, stick, secondary);
            c.action = action;
            c.normalX = normalX;
            c.normalY = normalY;
            c.scale = scale;
            c.opacity = opacity;
            c.deadzone = deadzone;
            c.sensitivity = sensitivity;
            c.enabled = enabled;
            c.look = look;
            c.dragFire = dragFire;
            return c;
        }

        boolean hit(float px, float py) {
            return hit(px, py, 1);
        }

        boolean hit(float px, float py, float margin) {
            float dx = px - x, dy = py - y, r = radius * margin;
            return dx * dx + dy * dy <= r * r;
        }
    }

    static final class State {
        int buttons, lt, rt, lx, ly, rx, ry;

        boolean neutral() {
            return (buttons | lt | rt | lx | ly | rx | ry) == 0;
        }
    }

    private static final class Pointer {
        final Control control;
        final float downX, downY;
        float x, y;
        boolean dragged, camera;

        Pointer(Control c, float x, float y) {
            control = c;
            downX = this.x = x;
            downY = this.y = y;
        }
    }

    final LinkedHashMap<String, TouchProfiles.Profile> profiles = new LinkedHashMap<>();
    final LinkedHashMap<String, Placement> placements = new LinkedHashMap<>();
    ArrayList<Control> controls;
    String profile = TouchProfiles.CODM;
    private final LinkedHashMap<Integer, Pointer> pointers = new LinkedHashMap<>();
    private int lookPointer = -1, lookX, lookY;
    private float pendingX, pendingY, left, top, width = 1, height = 1;

    boolean gyroEnabled = true;
    float gyroSensitivity = 1.0f;
    private float gyroAccumX, gyroAccumY;
    private boolean gyroActive;
    private static final int GYRO_POINTER_ID = 9999;

    private boolean sprint;
    boolean autoAim, editing, aimDrag = true, stickSprint = true;
    float sprintThreshold = .85f, touchSlop = 8, unit = 1;
    Camera camera;
    private final TouchAdsFire adsFire = new TouchAdsFire();
    private long now;
    int fireMode;
    long fireRepeatMs = 220;

    void time(long uptime) {
        now = uptime;
    }

    long nextChange() {
        return autoAim ? adsFire.nextChange(now) : -1;
    }

    private boolean combined(Control c) {
        return autoAim && c != null && c.action.equals("shoot");
    }

    TouchController() {
        profiles.put(TouchProfiles.XBOX, TouchProfiles.defaults(TouchProfiles.XBOX));
        profiles.put(TouchProfiles.CODM, TouchProfiles.defaults(TouchProfiles.CODM));
        profiles.put(TouchProfiles.CUSTOM, profiles.get(TouchProfiles.CODM).copy(TouchProfiles.CUSTOM, "Personalizado"));
        controls = profiles.get(profile).controls;
    }

    static float clamp(float v, float lo, float hi) {
        return Float.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
    }

    TouchProfiles.Profile currentProfile() {
        return profiles.get(profile);
    }

    void clear() {
        pointers.clear();
        lookPointer = -1;
        lookX = 0;
        lookY = 0;
        pendingX = 0;
        pendingY = 0;
        gyroAccumX = 0;
        gyroAccumY = 0;
        gyroActive = false;
        sprint = false;
    }

    boolean pressed(Control c) {
        if (c == null) return false;
        for (Map.Entry<Integer, Pointer> entry : pointers.entrySet()) {
            Pointer p = entry.getValue();
            if (p != null && p.control == c) {
                return true;
            }
        }
        return false;
    }

    float[] thumb(Control c) {
        if (c == null) return new float[] { 0f, 0f };
        for (Map.Entry<Integer, Pointer> entry : pointers.entrySet()) {
            Pointer p = entry.getValue();
            if (p != null && p.control == c) {
                float maxR = Math.max(1f, c.radius);
                float nx = clamp((p.x - c.x) / maxR, -1f, 1f);
                float ny = clamp((p.y - c.y) / maxR, -1f, 1f);
                return new float[] { nx, ny };
            }
        }
        return new float[] { 0f, 0f };
    }

    void selectProfile(String id) {
        if (!profiles.containsKey(id)) return;
        clear();
        profile = id;
        controls = profiles.get(id).controls;
        geometry();
    }

    String duplicateProfile(String name) {
        String id = "custom:" + java.util.UUID.randomUUID();
        profiles.put(id, currentProfile().copy(id, name));
        selectProfile(id);
        return id;
    }

    void resetProfile() {
        clear();
        TouchProfiles.Profile p = TouchProfiles.defaults(currentProfile().base);
        TouchProfiles.Profile old = currentProfile();
        old.controls.clear();
        old.controls.addAll(p.controls);
        geometry();
    }

    Control addControl(String action) {
        if (action.equals("run")) throw new IllegalArgumentException("Sprint belongs to the movement stick");
        String id = action;
        int n = 2;
        while (find(id) != null) id = action + "#" + n++;
        Control c = TouchProfiles.control(id, action, null, .5f, .5f, action.equals("move") ? .36f : .13f);
        controls.add(c);
        geometry();
        return c;
    }

    Control find(String id) {
        for (Control c : controls) if (c.id.equals(id)) return c;
        return null;
    }

    void remove(Control c) {
        clear();
        controls.remove(c);
    }

    void layout(float w, float h, float left, float top, float right, float bottom) {
        clear();
        this.left = left;
        this.top = top;
        width = Math.max(1, w - left - right);
        height = Math.max(1, h - top - bottom);
        unit = height / 360f;
        geometry();
    }

    private void geometry() {
        for (Control c : controls) {
            c.radius = c.baseRadius * unit * c.scale;
            c.x = left + c.normalX * width;
            c.y = top + c.normalY * height;
        }
    }

    void place(Control c, float x, float y, float scale) {
        c.normalX = clamp((x - left) / width, 0, 1);
        c.normalY = clamp((y - top) / height, 0, 1);
        c.scale = clamp(scale, .25f, 3);
        geometry();
    }

    boolean visible(Control c) {
        return c.enabled || editing;
    }

    Control hit(float x, float y) {
        if (controls == null) return null;
        for (int kind = 0; kind < 2; ++kind) {
            for (int i = controls.size() - 1; i >= 0; --i) {
                Control c = controls.get(i);
                if (!visible(c)) continue;
                if ((kind == 0 && c.secondary) || (kind == 1 && !c.secondary)) continue;
                if (c.hit(x, y)) return c;
            }
        }
        return null;
    }
}
