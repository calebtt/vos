package com.vos.fixture.vtb;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Minimal external VTB v0 provider fixture service (eval-only, M5-VTB-01).
 *
 * <p>Runs in its own APK/UID ({@code com.vos.fixture.vtb} or {@code com.vos.fixture.vtb.foreign})
 * so {@code VtbLiveProbe} can exercise real cross-UID {@code PackageManager} discovery, remote
 * {@code res/raw/vtb_tools.json} parsing, {@code AndroidVtbCallerResolver} cert pinning, Binder
 * tool execution, and foreign-signer spoof refusal on live Android 15/16.
 */
public final class VtbFixtureService extends Service {
    public static final String DESCRIPTOR = "com.vos.fixture.vtb.IVtbFixture";
    public static final int TRANSACTION_INVOKE = IBinder.FIRST_CALL_TRANSACTION;

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != TRANSACTION_INVOKE) {
                return super.onTransact(code, data, reply, flags);
            }
            data.enforceInterface(DESCRIPTOR);
            String toolId = data.readString();
            String argsJson = data.readString();
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true);
                out.put("tool", toolId == null ? "" : toolId);
                out.put("remote_uid", Process.myUid());
                out.put("remote_pkg", getPackageName());
                out.put("caller_uid", Binder.getCallingUid());
                out.put("args_len", argsJson == null ? 0 : argsJson.length());
            } catch (JSONException e) {
                throw new RemoteException("json error: " + e.getMessage());
            }
            reply.writeNoException();
            reply.writeString(out.toString());
            return true;
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
