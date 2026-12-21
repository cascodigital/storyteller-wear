package com.cascodigital.storyteller.setup;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

/** Headless ADB instrumentation helper to provision server URL and Bearer token without typing on a watch screen. */
public class Setup extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        String server = args == null ? null : args.getString("server");
        String token = args == null ? null : args.getString("token");
        SharedPreferences.Editor ed = getTargetContext()
                .getSharedPreferences("story", Context.MODE_PRIVATE)
                .edit();
        boolean changed = false;
        if (server != null && !server.trim().isEmpty()) {
            String normalized = server.trim().replaceAll("/+$", "");
            if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
                normalized = "http://" + normalized;
            }
            ed.putString("server", normalized);
            changed = true;
        }
        if (token != null && !token.trim().isEmpty()) {
            ed.putString("token", token.trim());
            changed = true;
        }
        boolean ok = changed && ed.commit();
        Bundle result = new Bundle();
        result.putString("configured", Boolean.toString(ok));
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }
}
