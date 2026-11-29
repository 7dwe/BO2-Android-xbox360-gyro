// SPDX-License-Identifier: GPL-3.0-only
package org.bo2port.diagnostic;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import org.json.JSONObject;
import org.libsdl.app.SDLActivity;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public final class GameActivity extends LandscapeSDLActivity {
    private String runId;
    private TouchControlsView controls;
    private GameMenuLayout gameMenu;
    private ControlLayoutEditor controlEditor;
    static volatile boolean resourceForeground;
    private GameResourceMonitor resourceMonitor;

    private android.hardware.SensorManager sensorManager;
    private android.hardware.Sensor gyroSensor;
    private TouchController touchControllerRef;
    private long lastGyroTimestampNs;
    private static final float GYRO_NOISE_THRESHOLD = 0.015f;

    private final android.hardware.SensorEventListener gyroListener = new android.hardware.SensorEventListener() {
        @Override
        public void onSensorChanged(android.hardware.SensorEvent event) {
            if (event == null || event.sensor.getType() != android.hardware.Sensor.TYPE_GYROSCOPE) return;
            if (touchControllerRef == null || !touchControllerRef.gyroEnabled || !resourceForeground) return;
            if (gameMenu != null && (gameMenu.isEditing() || gameMenu.isMenuOpen())) {
                touchControllerRef.stopGyroLook();
                lastGyroTimestampNs = 0L;
                return;
            }
            if (lastGyroTimestampNs == 0L) {
                lastGyroTimestampNs = event.timestamp;
                return;
            }
            float dt = (event.timestamp - lastGyroTimestampNs) * 1.0e-9f;
            lastGyroTimestampNs = event.timestamp;
            if (dt <= 0f || dt > 0.1f) return;

            float rotX = event.values[0];
            float rotZ = event.values[2];

            float yawRadPerSec = -rotZ;
            float pitchRadPerSec = -rotX;

            if (Math.abs(yawRadPerSec) < GYRO_NOISE_THRESHOLD) yawRadPerSec = 0f;
            if (Math.abs(pitchRadPerSec) < GYRO_NOISE_THRESHOLD) pitchRadPerSec = 0f;

            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float scalePx = Math.max(dm.widthPixels, dm.heightPixels) * 0.85f;
            float dxPx = yawRadPerSec * dt * scalePx;
            float dyPx = pitchRadPerSec * dt * scalePx;

            touchControllerRef.onGyroDelta(dxPx, dyPx);
        }

        @Override
        public void onAccuracyChanged(android.hardware.Sensor sensor, int accuracy) {}
    };

    private void initGyroSensor() {
        sensorManager = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensorManager != null) {
            gyroSensor = sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
        }
    }

    private void registerGyroSensor() {
        lastGyroTimestampNs = 0L;
        if (sensorManager != null && gyroSensor != null && touchControllerRef != null && touchControllerRef.gyroEnabled) {
            sensorManager.registerListener(gyroListener, gyroSensor, android.hardware.SensorManager.SENSOR_DELAY_GAME);
        }
    }

    private void unregisterGyroSensor() {
        lastGyroTimestampNs = 0L;
        if (sensorManager != null) {
            sensorManager.unregisterListener(gyroListener);
        }
        if (touchControllerRef != null) {
            touchControllerRef.stopGyroLook();
        }
    }

    private native String nativePerformanceSnapshot();
    private native void nativeGpuProfileForeground(boolean foreground);
    private void profileForeground(boolean foreground) {
        try {
            nativeGpuProfileForeground(foreground);
        } catch (LinkageError ignored) {}
    }

    static final String CAMPAIGN_LIBRARY = "bo2cp";
    private boolean campaign() {
        return "cp".equals(getIntent().getStringExtra("game_mode"));
    }

    @Override
    protected String[] getLibraries() {
        return new String[]{"c++_shared", "SDL3", campaign() ? CAMPAIGN_LIBRARY : "bo2game"};
    }

    private static volatile java.lang.ref.WeakReference<GameActivity> current = new java.lang.ref.WeakReference<>(null);

    static boolean requestRelaunch(String program) {
        GameActivity activity = current.get();
        String mode = "bo2cp".equals(program) ? "cp" : "bo2zm".equals(program) ? "zm" : null;
        if (activity == null || mode == null) return false;
        return ModeTransition.request(activity, mode);
    }

    private native boolean nativeConfigureGame(
        int header, int[] parts, int update, int[] dlc, String[] dlcNames,
        String game, String files, String libraries, String run,
        boolean detailedGpuMarks, boolean batchDraws, boolean gpuPassProfile,
        boolean transferDstTrial, boolean disableScenePass, boolean disableSceneTransfers,
        boolean disableOutputRead, int scenePassMode, boolean disableAsyncPipelines
    );

    private native void nativeTouchState(int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    private native boolean nativeTouchRelativeAvailable();
    private native void nativeTouchLook(int action, int pointer, float x, float y, float width, float height);

    private void sendTouch(TouchController.State s) {
        try {
            nativeTouchState(s.buttons, s.lt, s.rt, s.lx, s.ly, s.rx, s.ry);
        } catch (LinkageError ignored) {}
    }

    static void writeCheckpoint(File directory, JSONObject value) throws Exception {
        android.util.AtomicFile file = new android.util.AtomicFile(new File(directory, "game-start-checkpoint.json"));
        FileOutputStream stream = null;
        try {
            stream = file.startWrite();
            stream.write(value.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (Exception e) {
            if (stream != null) file.failWrite(stream);
            throw e;
        }
    }

    private static final java.util.regex.Pattern EXTRA_CVAR =
        java.util.regex.Pattern.compile("^--(bo2zm_|stfs_read_cache_|present_|android_)[A-Za-z0-9_]+=[A-Za-z0-9_.\\-]{1,32}$");

    static String switchName(String token) {
        if (token == null || !token.startsWith("--")) return "";
        int eq = token.indexOf('=');
        return eq > 2 ? token.substring(2, eq) : token.substring(2);
    }

    static String[] mergeSwitches(String[] base, java.util.List<String> extras, StringBuilder replaced) {
        java.util.ArrayList<String> all = new java.util.ArrayList<>(java.util.Arrays.asList(base));
        for (String token : extras) {
            String name = switchName(token);
            int at = -1;
            for (int i = 0; i < all.size() && !name.isEmpty(); i++) {
                if (switchName(all.get(i)).equals(name)) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                all.add(token);
                continue;
            }
            if (replaced != null) replaced.append(all.get(at)).append(" -> ").append(token).append(' ');
            all.set(at, token);
        }
        return all.toArray(new String[0]);
    }

    static String[] concat(String[]... parts) {
        java.util.ArrayList<String> all = new java.util.ArrayList<>();
        for (String[] part : parts) all.addAll(java.util.Arrays.asList(part));
        return all.toArray(new String[0]);
    }

    private String[] withExtraCvars(String[] base) {
        java.util.ArrayList<String> requested = new java.util.ArrayList<>();
        try {
            String fromIntent = getIntent().getStringExtra("extra_cvars");
            if (fromIntent != null) for (String token : fromIntent.trim().split("\\s+")) requested.add(token);
            File external = getExternalFilesDir(null);
            File list = external == null ? null : new File(external, "bo2-extra-cvars.txt");
            if (list != null && list.isFile() && list.length() < 4096) {
                for (String line : new String(java.nio.file.Files.readAllBytes(list.toPath()), StandardCharsets.UTF_8).split("\\R"))
                    for (String token : line.trim().split("\\s+")) requested.add(token);
            }
        } catch (Exception | LinkageError ignored) {}

        StringBuilder applied = new StringBuilder();
        java.util.ArrayList<String> accepted = new java.util.ArrayList<>();
        for (String token : requested) {
            if (token.isEmpty()) continue;
            if (EXTRA_CVAR.matcher(token).matches()) {
                accepted.add(token);
                applied.append(token).append(' ');
            } else {
                android.util.Log.w("BO2", "Ignored extra switch: " + token);
            }
        }

        StringBuilder replaced = new StringBuilder();
        String[] all = mergeSwitches(base, accepted, replaced);
        if (applied.length() > 0) android.util.Log.i("BO2", "Extra switches applied: " + applied);
        if (replaced.length() > 0) android.util.Log.i("BO2", "Extra switches replacing launcher ones: " + replaced);
        return all;
    }

    @Override
    protected String[] getArguments() {
        runId = getIntent().getStringExtra("run_id");
        File zip = null;
        try {
            JSONObject progress = new JSONObject()
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("run_id", runId)
                .put("phase", "game_prepare_private_inputs")
                .put("status", "starting")
                .put("game_entry_executed", false);
            writeCheckpoint(getFilesDir(), progress);

            Uri tree = Uri.parse(getIntent().getStringExtra("game_tree"));
            PipelineLibrary.installBundledList(this);

            GameShaderAssets.removeBundledCopy(this);
            JSONObject imported = GameShaderAssets.imported(this);
            final boolean useLibrary = imported != null && getIntent().getBooleanExtra("use_imported_library", true);
            JSONObject libraryInfo = imported != null ? imported : new JSONObject().put("external_library", false).put("shaders", 0);
            libraryInfo.put("used_by_game", useLibrary).put("runtime_translation", true);
            android.util.Log.i("BO2", useLibrary
                ? "Imported shader library used as an acceleration; missing shaders translated"
                : "No shader library used: every shader is translated on the device");

            android.util.AtomicFile shaderCheckpoint = new android.util.AtomicFile(new File(getFilesDir(), "game-active-shader-library.json"));
            FileOutputStream shaderStream = null;
            try {
                shaderStream = shaderCheckpoint.startWrite();
                shaderStream.write(new JSONObject()
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("run_id", runId)
                    .put("library", libraryInfo)
                    .toString().getBytes(StandardCharsets.UTF_8));
                shaderCheckpoint.finishWrite(shaderStream);
            } catch (Exception error) {
                if (shaderStream != null) shaderCheckpoint.failWrite(shaderStream);
                throw error;
            }

            File cache = new File(getCacheDir(), "game-inputs");
            if (!cache.isDirectory() && !cache.mkdirs()) throw new java.io.IOException("Cannot create game input staging");
            File[] old = cache.listFiles();
            if (old != null) for (File item : old) RuntimeInputImporter.remove(item);

            zip = File.createTempFile("game-inputs-", ".zip", getCacheDir());
