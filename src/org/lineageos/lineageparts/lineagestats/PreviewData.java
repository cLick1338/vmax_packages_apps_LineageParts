/*
 * SPDX-FileCopyrightText: 2012 The CyanogenMod Project
 * SPDX-FileCopyrightText: 2017-2023 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.lineageparts.lineagestats;

import android.content.Context;
import android.os.Bundle;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;

import org.json.JSONException;
import org.lineageos.lineageparts.R;
import org.lineageos.lineageparts.SettingsPreferenceFragment;

public class PreviewData extends SettingsPreferenceFragment {
    private static final String RAW = "preview_raw";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        addPreferencesFromResource(R.xml.preview_data);

        final PreferenceScreen prefSet = getPreferenceScreen();
        final Context context = requireActivity();

        // same builder as the upload, so this is the exact request body; reading the
        // battery history and dumps takes a moment, so build it off the main thread
        final Preference raw = prefSet.findPreference(RAW);
        raw.setSummary("\u2026");
        new Thread(() -> {
            String text;
            try {
                text = StatsUploadJobService.buildStatsRequest(context,
                        Utilities.getUniqueID(context), Utilities.getDevice(),
                        Utilities.getModVersion(), Utilities.getCountryCode(context),
                        Utilities.getResolution(context), true).request.toString(2);
            } catch (JSONException | RuntimeException e) {
                text = e.toString();
            }
            final String summary = text;
            context.getMainExecutor().execute(() -> raw.setSummary(summary));
        }, "StatsPreview").start();
    }
}
