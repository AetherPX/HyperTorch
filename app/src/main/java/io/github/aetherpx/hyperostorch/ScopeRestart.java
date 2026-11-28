package io.github.aetherpx.hyperostorch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.service.XposedService;

final class ScopeRestart {
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PLUGIN = "miui.systemui.plugin";
    private static final String TAG = "HyperOSTorch";
    private static final int AUTH_SECONDS = 60;

    record Result(int message, Map<String, Integer> targets) {
        Result(int message) {
            this(message, Map.of());
        }

        String describe(Context context) {
            List<String> lines = new ArrayList<>();
            if (message != 0) {
                lines.add(context.getString(message));
            }
            targets.forEach((pkg, status) -> {
                int label = pkg.equals(SYSTEM_UI) ? R.string.restart_system_ui : R.string.restart_plugin;
                lines.add(context.getString(R.string.restart_target_status,
                        context.getString(label), context.getString(status)));
            });
            return String.join("\n", lines);
        }
    }

    static Result run(Context context, XposedService service) {
        List<String> scope;
        try {
            scope = service.getScope();
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot read module scope", error);
            return new Result(R.string.restart_scope_unavailable);
        }

        Map<String, Integer> targets = new LinkedHashMap<>();
        StringBuilder calls = new StringBuilder();
        try {
            // Stop the plugin first: the persistent host may load it again as it restarts.
            for (String pkg : List.of(PLUGIN, SYSTEM_UI)) {
                if (!scope.contains(pkg)) {
                    continue;
                }
                try {
                    int uid = context.getPackageManager().getPackageUid(pkg, 0);
                    targets.put(pkg, R.string.restart_failed); // Until the shell confirms an outcome.
                    calls.append("\nrestart_app ").append(pkg).append(' ').append(uid)
                            .append(" '").append(pkg.replace(".", "[.]")).append("'\n");
                } catch (PackageManager.NameNotFoundException missing) {
                    targets.put(pkg, R.string.restart_not_installed);
                }
            }
            if (targets.isEmpty()) {
                return new Result(R.string.restart_empty);
            }
            if (calls.length() == 0) {
                return new Result(0, targets);
            }
            String script;
            try (InputStream input = context.getResources().openRawResource(R.raw.restart_scope)) {
                script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            long deadline = SystemClock.elapsedRealtime() / 1000 + AUTH_SECONDS;
            return runSu(context, "deadline=" + deadline + "\n" + script + calls, targets);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Result(R.string.restart_failed, targets);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Cannot restart scoped apps", error);
            return new Result(R.string.restart_failed, targets);
        }
    }

    private static Result runSu(Context context, String command, Map<String, Integer> targets)
            throws IOException, InterruptedException {
        // A regular file avoids pipe backpressure or a reader stuck behind a detached su child.
        File output = File.createTempFile("scope-restart-", ".log", context.getCacheDir());
        try {
            Process process;
            try {
                process = new ProcessBuilder("su", "-c", command)
                        .redirectInput(new File("/dev/null"))
                        .redirectErrorStream(true)
                        .redirectOutput(output)
                        .start();
            } catch (IOException | SecurityException error) {
                Log.w(TAG, "Cannot start su", error);
                return new Result(R.string.restart_no_root);
            }
            boolean completed;
            try {
                completed = process.waitFor(AUTH_SECONDS + 30, TimeUnit.SECONDS);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }

            boolean authorized = false;
            try (BufferedReader input = Files.newBufferedReader(output.toPath(), StandardCharsets.UTF_8)) {
                String line;
                while ((line = input.readLine()) != null) {
                    if (line.equals("root")) {
                        authorized = true;
                    } else if (authorized) {
                        String[] fields = line.split(" ", 2);
                        if (fields.length == 2 && targets.containsKey(fields[0])) {
                            targets.put(fields[0], switch (fields[1]) {
                                case "idle" -> R.string.restart_idle;
                                case "restarted" -> R.string.restart_confirmed;
                                case "on_demand" -> R.string.restart_on_demand;
                                case "not_back" -> R.string.restart_not_back;
                                default -> R.string.restart_failed;
                            });
                        }
                    }
                }
            }
            if (!completed) {
                return new Result(R.string.restart_timeout, authorized ? targets : Map.of());
            }
            if (!authorized) {
                return new Result(R.string.restart_no_root);
            }
            if (process.exitValue() == 124) {
                return new Result(R.string.restart_timeout); // The late grant did not run any action.
            }
            return new Result(process.exitValue() == 0 ? 0 : R.string.restart_failed, targets);
        } finally {
            Files.deleteIfExists(output.toPath());
        }
    }
}
