package com.tool.myclonetool;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

/**
 * Receives the result of the PackageInstaller session. If Android asks for a
 * user confirmation, the intent contained in EXTRA_INTENT is launched.
 */
public final class InstallResultReceiver extends BroadcastReceiver {

    static final String ACTION_INSTALL_COMMIT = "com.tool.myclonetool.INSTALL_COMMIT";
    static final String EXTRA_NEW_PACKAGE = "new_package";

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        String newPackage = intent.getStringExtra(EXTRA_NEW_PACKAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = getExtraIntent(intent);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirm);
            }
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "安装成功：" + newPackage, Toast.LENGTH_LONG).show();
        } else {
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.d("dc_tag", message);
            Toast.makeText(context,
                    "安装失败(" + status + ")：" + message, Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent getExtraIntent(Intent intent) {
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }
}
