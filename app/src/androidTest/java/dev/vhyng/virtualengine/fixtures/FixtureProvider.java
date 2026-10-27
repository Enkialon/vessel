package dev.vhyng.virtualengine.fixtures;

import android.app.Application;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

public class FixtureProvider extends ContentProvider {
    @Override public boolean onCreate() {
        Context app = getContext();
        if (!(app instanceof Application) || app.getApplicationContext() != app) {
            throw new IllegalStateException("Provider must use the guest Application");
        }
        if ((app.getApplicationInfo().flags & ApplicationInfo.FLAG_INSTALLED) != 0
                || app.getApplicationInfo().targetSdkVersion <= 0) {
            throw new IllegalStateException("Guest manifest metadata must retain its real SDK and virtual installation state");
        }
        try {
            ProviderInfo provider = app.getPackageManager().getProviderInfo(
                    new ComponentName(app.getPackageName(), FixtureProvider.class.getName()), PackageManager.GET_META_DATA);
            ApplicationInfo queried = app.getPackageManager().getApplicationInfo(app.getPackageName(), 0);
            if (!"org.example.guest.fixture.store".equals(provider.authority)
                    || (queried.flags & ApplicationInfo.FLAG_INSTALLED) != 0
                    || queried.targetSdkVersion != app.getApplicationInfo().targetSdkVersion) {
                throw new IllegalStateException("Guest metadata queries must agree");
            }
        } catch (PackageManager.NameNotFoundException error) {
            throw new IllegalStateException("Guest must resolve its own declared provider", error);
        }
        return app.getSharedPreferences("fixture-provider", 0).edit().putBoolean("created", true).commit();
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        result.putString("answer", arg);
        return result;
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
