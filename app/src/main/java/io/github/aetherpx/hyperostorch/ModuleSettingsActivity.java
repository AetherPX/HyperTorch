package io.github.aetherpx.hyperostorch;

import android.app.Activity;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import io.github.libxposed.service.XposedService;

public final class ModuleSettingsActivity extends Activity {
    private static final String FORM_LOADED = "form_loaded";
    private static final String TAG = "HyperOSTorch";

    private final Runnable serviceObserver = this::onServiceChanged;
    private final Runnable restartObserver = this::showRestartStatus;
    private SharedPreferences preferences;
    private ComponentName launcher;
    private Switch hideIcon;
    private Button restart;
    private TextView restartStatus;
    private EditText minimum;
    private EditText maximum;
    private EditText node;
    private Button save;
    private Button defaults;
    private TextView status;
    private TextView feedback;
    private int connection;
    private boolean formLoaded;
    private boolean saving;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        setContentView(R.layout.activity_settings);
        View scroll = findViewById(R.id.settings_scroll);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        scroll.requestApplyInsets();

        minimum = findViewById(R.id.minimum);
        maximum = findViewById(R.id.maximum);
        node = findViewById(R.id.node);
        save = findViewById(R.id.save);
        defaults = findViewById(R.id.defaults);
        status = findViewById(R.id.framework_status);
        feedback = findViewById(R.id.feedback);
        launcher = ComponentName.createRelative(this, ".SettingsActivity");
        hideIcon = findViewById(R.id.hide_icon);
        hideIcon.setOnClickListener(view -> setIconHidden(hideIcon.isChecked()));
        restart = findViewById(R.id.restart_scope);
        restartStatus = findViewById(R.id.restart_status);
        restart.setOnClickListener(view -> app().restartScope());
        formLoaded = state != null && state.getBoolean(FORM_LOADED);
        if (!formLoaded) {
            showSettings(TorchSettings.DEFAULTS);
        }
        save.setOnClickListener(view -> saveSettings());
        defaults.setOnClickListener(view -> {
            showSettings(TorchSettings.DEFAULTS);
            feedback.setText(R.string.defaults_loaded);
        });
        updateActions();
    }

    @Override
    protected void onStart() {
        super.onStart();
        app().addServiceObserver(serviceObserver);
        app().addRestartObserver(restartObserver);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshIconSwitch();
    }

    @Override
    protected void onStop() {
        app().removeServiceObserver(serviceObserver);
        app().removeRestartObserver(restartObserver);
        connection++;
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean(FORM_LOADED, formLoaded);
        super.onSaveInstanceState(state);
    }

    private TorchApplication app() {
        return (TorchApplication) getApplication();
    }

    private void onServiceChanged() {
        XposedService service = app().service();
        showRestartStatus();
        int attempt = ++connection;
        preferences = null;
        if (saving) {
            feedback.setText(null);
        }
        saving = false;
        status.setText(service == null ? R.string.framework_waiting : R.string.framework_connecting);
        updateActions();
        if (service == null) {
            return;
        }

        app().worker().execute(() -> {
            try {
                int api = service.getApiVersion();
                if (api < XposedService.API_102) {
                    runOnUiThread(() -> showServiceStatus(attempt,
                            getString(R.string.framework_incompatible, api)));
                    return;
                }
                String label = getString(R.string.framework_connected, service.getFrameworkName(), api);
                SharedPreferences remote = service.getRemotePreferences(TorchSettings.GROUP);
                TorchSettings saved = TorchSettings.read(remote);
                runOnUiThread(() -> {
                    if (attempt != connection) {
                        return;
                    }
                    if (!formLoaded) {
                        showSettings(saved);
                        formLoaded = true;
                    }
                    preferences = remote;
                    showServiceStatus(attempt, label);
                    updateActions();
                });
            } catch (RuntimeException error) {
                Log.w(TAG, "Cannot read remote preferences", error);
                runOnUiThread(() -> showServiceStatus(attempt, getString(R.string.framework_unavailable)));
            }
        });
    }

    private void showServiceStatus(int attempt, String message) {
        if (attempt == connection) {
            status.setText(message);
        }
    }

    private void showSettings(TorchSettings settings) {
        minimum.setText(Integer.toString(settings.minimum()));
        maximum.setText(Integer.toString(settings.maximum()));
        node.setText(settings.node());
        minimum.setError(null);
        maximum.setError(null);
        node.setError(null);
    }

    private void saveSettings() {
        SharedPreferences remote = preferences;
        if (remote == null || saving) {
            return;
        }
        int min = readBrightness(minimum);
        if (min < 1) {
            return;
        }
        int max = readBrightness(maximum);
        if (max < 1) {
            return;
        }
        if (max < min) {
            showFieldError(maximum, R.string.range_error);
            return;
        }
        String path = node.getText().toString().trim();
        if (!TorchSettings.isNodePath(path)) {
            showFieldError(node, R.string.path_error);
            return;
        }

        TorchSettings settings = new TorchSettings(min, max, path);
        int attempt = connection;
        saving = true;
        feedback.setText(R.string.saving);
        updateActions();
        app().worker().execute(() -> {
            boolean written = false;
            try {
                written = settings.save(remote);
            } catch (RuntimeException error) {
                Log.w(TAG, "Cannot save remote preferences", error);
            }
            int message = written ? R.string.saved : R.string.save_failed;
            runOnUiThread(() -> {
                if (attempt == connection) {
                    saving = false;
                    feedback.setText(message);
                    updateActions();
                }
            });
        });
    }

    private int readBrightness(EditText field) {
        try {
            int value = Integer.parseInt(field.getText().toString().trim());
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Empty, non-numeric and out-of-range entries use the same message.
        }
        showFieldError(field, R.string.brightness_error);
        return 0;
    }

    private void showFieldError(EditText field, int message) {
        field.setError(getString(message));
        field.requestFocus();
    }

    private void refreshIconSwitch() {
        int state = getPackageManager().getComponentEnabledSetting(launcher);
        hideIcon.setChecked(state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                && state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED);
    }

    private void setIconHidden(boolean hidden) {
        try {
            getPackageManager().setComponentEnabledSetting(launcher,
                    hidden ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    PackageManager.DONT_KILL_APP);
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot change launcher alias", error);
            Toast.makeText(this, R.string.icon_change_failed, Toast.LENGTH_SHORT).show();
        }
        refreshIconSwitch();
    }

    private void showRestartStatus() {
        restart.setEnabled(app().service() != null && !app().restarting());
        restartStatus.setText(app().restartResult().describe(this));
    }

    private void updateActions() {
        boolean editable = preferences != null && !saving;
        minimum.setEnabled(editable);
        maximum.setEnabled(editable);
        node.setEnabled(editable);
        save.setEnabled(editable);
        defaults.setEnabled(editable);
    }
}
