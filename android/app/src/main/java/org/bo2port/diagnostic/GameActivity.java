package org.bo2port.diagnostic;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONObject;

public class GameActivity extends Activity {
    private static final String TAG = "BO2";
    private static final Pattern EXTRA_CVAR = Pattern.compile(
            "^--(bo2m_|stfs_read_cache_|present_|android_)[A-Za-z0-9_.-]+=[A-Za-z0-9_.,\\\\-]{1,32}$");

    private String runId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        runId = getIntent() != null ? getIntent().getStringExtra("run_id") : null;
    }

    protected String[] getArguments() {
        Intent intent = getIntent();
        runId = intent != null ? intent.getStringExtra("run_id") : null;
        File zip = null;

        try {
            JSONObject progress = new JSONObject()
                    .put("app_version", "1.0")
                    .put("run_id", runId)
                    .put("phase", "game_prepare_private_inputs")
                    .put("status", "starting")
                    .put("game_entry_executed", false);
            writeCheckpoint(getFilesDir(), progress);

            Uri tree = (intent != null && intent.getStringExtra("game_tree") != null)
                    ? Uri.parse(intent.getStringExtra("game_tree"))
                    : null;
            if (tree != null) {
                Log.i(TAG, "Game tree URI: " + tree);
            }

            AtomicFile shaderCheckpoint = new AtomicFile(
                    new File(getFilesDir(), "game-active-shader-library.json"));
            FileOutputStream shaderStream = null;
            try {
                shaderStream = shaderCheckpoint.startWrite();
                JSONObject libraryInfo = new JSONObject()
                        .put("used_by_game", false)
                        .put("runtime_translation", true)
                        .put("shaders", 0);
                JSONObject payload = new JSONObject()
                        .put("app_version", "1.0")
                        .put("run_id", runId)
                        .put("library", libraryInfo);
                shaderStream.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                shaderCheckpoint.finishWrite(shaderStream);
            } catch (Exception error) {
                if (shaderStream != null) {
                    shaderCheckpoint.failWrite(shaderStream);
                }
                throw error;
            }

            File cache = new File(getCacheDir(), "game-inputs");
            if (!cache.isDirectory() && !cache.mkdirs()) {
                throw new java.io.IOException("Cannot create game input staging");
            }

            File[] old = cache.listFiles();
            if (old != null) {
                for (File item : old) {
                    deleteRecursive(item);
                }
            }

            zip = File.createTempFile("game-inputs-", ".zip", getCacheDir());
            String[] baseArgs = new String[] { "--gyro" };
            return withExtraCvars(baseArgs);
        } catch (Exception e) {
            Log.e(TAG, "Failed preparing game inputs", e);
            return new String[0];
        } finally {
            if (zip != null && zip.exists()) {
                Log.d(TAG, "Staging archive ready: " + zip.getName());
            }
        }
    }

    private void writeCheckpoint(File dir, JSONObject data) {
        File out = new File(dir, "game-checkpoint.json");
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(data.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "Could not write checkpoint", e);
        }
    }

    private void deleteRecursive(File target) {
        if (target == null || !target.exists()) {
            return;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private String[] withExtraCvars(String[] base) {
        ArrayList<String> requested = new ArrayList<>();
        try {
            Intent intent = getIntent();
            String fromIntent = intent != null ? intent.getStringExtra("extra_cvars") : null;
            if (fromIntent != null) {
                for (String token : fromIntent.trim().split("\\s+")) {
                    if (!token.isEmpty()) {
                        requested.add(token);
                    }
                }
            }
            File external = getExternalFilesDir(null);
            File list = external != null ? new File(external, "bo2-extra-cvars.txt") : null;
            if (list != null && list.isFile() && list.length() <= 4096) {
                for (String line : new String(Files.readAllBytes(list.toPath()), StandardCharsets.UTF_8)
                        .split("\\R")) {
                    for (String token : line.trim().split("\\s+")) {
                        if (!token.isEmpty()) {
                            requested.add(token);
                        }
                    }
                }
            }
        } catch (Exception | LinkageError ignored) {
        }

        StringBuilder applied = new StringBuilder();
        ArrayList<String> accepted = new ArrayList<>();
        for (String token : requested) {
            if (token.isEmpty()) {
                continue;
            }
            if (EXTRA_CVAR.matcher(token).matches()) {
                accepted.add(token);
                applied.append(token).append(' ');
            } else {
                Log.w(TAG, "Ignored extra switch: " + token);
            }
        }

        StringBuilder replaced = new StringBuilder();
        String[] all = mergeSwitches(base, accepted, replaced);
        if (applied.length() > 0) {
            Log.i(TAG, "Extra switches applied: " + applied);
        }
        if (replaced.length() > 0) {
            Log.i(TAG, "Extra switches replacing launcher ones: " + replaced);
        }
        return all;
    }

    static String switchName(String token) {
        if (token == null || !token.startsWith("--")) {
            return "";
        }
        int eq = token.indexOf('=');
        return eq > 2 ? token.substring(2, eq) : token.substring(2);
    }

    static String[] mergeSwitches(String[] base, List<String> extras, StringBuilder replaced) {
        ArrayList<String> all = new ArrayList<>(Arrays.asList(base));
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
            if (replaced != null) {
                replaced.append(all.get(at)).append(" -> ").append(token).append(' ');
            }
            all.set(at, token);
        }
        return all.toArray(new String[0]);
    }

    static String[] concat(String[]... parts) {
        ArrayList<String> all = new ArrayList<>();
        for (String[] part : parts) {
            if (part != null) {
                all.addAll(Arrays.asList(part));
            }
        }
        return all.toArray(new String[0]);
    }
                    }
