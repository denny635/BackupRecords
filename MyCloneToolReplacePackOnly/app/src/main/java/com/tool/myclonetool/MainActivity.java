package com.tool.myclonetool;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Filter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MyCloneTool";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService appLoader = Executors.newSingleThreadExecutor();
    private final StringBuilder logBuilder = new StringBuilder();

    private AutoCompleteTextView packageInput;
    private Button pickAppButton;
    private Button cloneButton;
    private ProgressBar progress;
    private TextView logView;
    private ScrollView logScroll;

    private List<AppEntry> allApps = new ArrayList<>();
    private volatile boolean loadingApps;
    private volatile boolean busy;
    private boolean appsLogged;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        packageInput = findViewById(R.id.edit_source_package);
        pickAppButton = findViewById(R.id.btn_pick_app);
        cloneButton = findViewById(R.id.btn_clone);
        progress = findViewById(R.id.progress);
        logView = findViewById(R.id.tv_log);
        logScroll = findViewById(R.id.scroll_log);

        pickAppButton.setEnabled(false);
        pickAppButton.setOnClickListener(v -> showAppPickerDialog());

        packageInput.setOnClickListener(v -> packageInput.showDropDown());
        packageInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                packageInput.showDropDown();
            }
        });
        packageInput.setOnItemClickListener((parent, view, position, id) -> {
            AppEntry entry = (AppEntry) parent.getItemAtPosition(position);
            if (entry != null) {
                selectApp(entry);
            }
        });

        cloneButton.setOnClickListener(v -> startClone());
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadInstalledApps();
    }

    /**
     * Reads launchable installed applications (name, package and icon) through
     * PackageManager. Icons are loaded on a worker thread to keep the UI smooth.
     */
    private void loadInstalledApps() {
        if (loadingApps) {
            return;
        }
        loadingApps = true;

        final android.content.Context appContext = getApplicationContext();
        appLoader.execute(() -> {
            PackageManager pm = appContext.getPackageManager();
            List<AppEntry> apps = new ArrayList<>();
            try {
                List<ApplicationInfo> installed = pm.getInstalledApplications(0);
                String self = appContext.getPackageName();
                for (ApplicationInfo info : installed) {
                    if (info.packageName.equals(self)) {
                        continue;
                    }
                    // Keep only launchable applications; framework packages
                    // without a launcher make the picker noisy.
                    if (pm.getLaunchIntentForPackage(info.packageName) == null) {
                        continue;
                    }
                    CharSequence label = pm.getApplicationLabel(info);
                    Drawable icon = null;
                    try {
                        icon = pm.getApplicationIcon(info);
                    } catch (Exception e) {
                        Log.w(TAG, "cannot load icon for " + info.packageName, e);
                    }
                    apps.add(new AppEntry(
                            label == null ? info.packageName : label.toString(),
                            info.packageName,
                            icon));
                }
                Collections.sort(apps, (a, b) -> a.label.compareToIgnoreCase(b.label));
            } catch (Exception e) {
                Log.e(TAG, "cannot read installed applications", e);
            }

            final List<AppEntry> result = apps;
            runOnUiThread(() -> {
                loadingApps = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                allApps = result;
                packageInput.setAdapter(new AppListAdapter(MainActivity.this, result));
                pickAppButton.setEnabled(!result.isEmpty());
                if (!appsLogged) {
                    appsLogged = true;
                    log("已自动读取 " + result.size()
                            + " 个可启动应用，点击输入框或“从图标列表选择应用”可选择。");
                }
            });
        });
    }

    /**
     * Popup picker with app icon, name and package name. A search box filters
     * both the application label and package name.
     */
    private void showAppPickerDialog() {
        if (allApps.isEmpty()) {
            Toast.makeText(this, "应用列表还在读取，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }

        View content = getLayoutInflater().inflate(R.layout.dialog_app_picker, null, false);
        EditText search = content.findViewById(R.id.edit_search);
        ListView list = content.findViewById(R.id.list_apps);

        AppListAdapter adapter = new AppListAdapter(this, allApps);
        list.setAdapter(adapter);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择源应用")
                .setView(content)
                .setNegativeButton("取消", null)
                .create();

        list.setOnItemClickListener((parent, view, position, id) -> {
            Object item = parent.getItemAtPosition(position);
            if (item instanceof AppEntry) {
                selectApp((AppEntry) item);
                dialog.dismiss();
            }
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                adapter.getFilter().filter(s);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        dialog.show();
    }

    private void selectApp(AppEntry entry) {
        packageInput.setError(null);
        packageInput.setText(entry.packageName);
        packageInput.setSelection(entry.packageName.length());
        packageInput.dismissDropDown();
        packageInput.clearFocus();
        hideKeyboard();
        log("已选择：" + entry.label + "  (" + entry.packageName + ")");
    }

    private void startClone() {
        if (busy) {
            return;
        }

        String sourcePackage = packageInput.getText().toString().trim();
        if (sourcePackage.isEmpty()) {
            packageInput.setError("请选择或输入已安装应用的包名");
            return;
        }
        packageInput.setError(null);

        if (!getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "请先允许本应用安装未知应用", Toast.LENGTH_LONG).show();
            openInstallPermissionSettings();
            return;
        }

        setBusy(true);
        clearLog();
        log("源包名：" + sourcePackage);

        executor.execute(() -> {
            try {
                CloneManager.Result result = CloneManager.cloneAndInstall(
                        getApplicationContext(), sourcePackage, this::postLog);
                postLog("新包名：" + result.newPackage);
                postLog("等待系统安装确认...");
            } catch (Throwable t) {
                Log.e(TAG, "clone failed", t);
                postLog("失败：" + t);
                postLog(Log.getStackTraceString(t));
            } finally {
                runOnUiThread(() -> setBusy(false));
            }
        });
    }

    private void openInstallPermissionSettings() {
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "cannot open install permission settings", e);
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        cloneButton.setEnabled(!value);
        pickAppButton.setEnabled(!value && !allApps.isEmpty());
        packageInput.setEnabled(!value);
        progress.setVisibility(value ? View.VISIBLE : View.GONE);
        cloneButton.setText(value ? "处理中..." : "修改包名并安装");
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(packageInput.getWindowToken(), 0);
        }
    }

    private void clearLog() {
        runOnUiThread(() -> {
            logBuilder.setLength(0);
            logView.setText("");
        });
    }

    private void postLog(String message) {
        runOnUiThread(() -> appendLog(message));
    }

    private void log(String message) {
        appendLog(message);
    }

    private void appendLog(String message) {
        logBuilder.append(message).append('\n');
        logView.setText(logBuilder.toString());
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        appLoader.shutdownNow();
        super.onDestroy();
    }

    private static final class AppEntry {
        final String label;
        final String packageName;
        final Drawable icon;

        AppEntry(String label, String packageName, Drawable icon) {
            this.label = label;
            this.packageName = packageName;
            this.icon = icon;
        }
    }

    private static final class AppListAdapter extends ArrayAdapter<AppEntry> {

        private final List<AppEntry> allApps;
        private final LayoutInflater inflater;

        AppListAdapter(MainActivity context, List<AppEntry> apps) {
            super(context, 0, new ArrayList<>(apps));
            this.allApps = new ArrayList<>(apps);
            this.inflater = LayoutInflater.from(context);
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            return createView(position, convertView, parent);
        }

        @Override
        public View getDropDownView(int position, View convertView, ViewGroup parent) {
            return createView(position, convertView, parent);
        }

        private View createView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = inflater.inflate(R.layout.item_app, parent, false);
            }
            AppEntry entry = getItem(position);
            if (entry != null) {
                ImageView icon = view.findViewById(R.id.app_icon);
                TextView label = view.findViewById(R.id.app_label);
                TextView packageName = view.findViewById(R.id.app_package);
                if (entry.icon != null) {
                    icon.setImageDrawable(entry.icon);
                } else {
                    icon.setImageDrawable(null);
                }
                label.setText(entry.label);
                packageName.setText(entry.packageName);
            }
            return view;
        }

        @Override
        public Filter getFilter() {
            return new Filter() {
                @Override
                protected FilterResults performFiltering(CharSequence constraint) {
                    String query = constraint == null
                            ? "" : constraint.toString().trim().toLowerCase(Locale.ROOT);
                    List<AppEntry> result = new ArrayList<>();
                    if (query.isEmpty()) {
                        result.addAll(allApps);
                    } else {
                        for (AppEntry entry : allApps) {
                            String label = entry.label.toLowerCase(Locale.ROOT);
                            String pkg = entry.packageName.toLowerCase(Locale.ROOT);
                            if (label.contains(query) || pkg.contains(query)) {
                                result.add(entry);
                            }
                        }
                    }
                    FilterResults results = new FilterResults();
                    results.values = result;
                    results.count = result.size();
                    return results;
                }

                @Override
                public CharSequence convertResultToString(Object resultValue) {
                    if (resultValue instanceof AppEntry) {
                        return ((AppEntry) resultValue).packageName;
                    }
                    return super.convertResultToString(resultValue);
                }

                @SuppressWarnings("unchecked")
                @Override
                protected void publishResults(CharSequence constraint, FilterResults results) {
                    clear();
                    if (results.values instanceof List) {
                        addAll((List<AppEntry>) results.values);
                    }
                    notifyDataSetChanged();
                }
            };
        }
    }
}
