package com.avin.avant4.car;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;
import com.avin.avant4.car.forgehost.IForgeHost;
import com.avin.avant4.car.forgehost.IForgeHostCallback;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** IForgeHost over TCP to the test on the PC (forge_usb.py, serve): one line out, its answers up to "." back;
 *  a second connection ("EVENTS") carries the lines the Forge sends by itself. */
public class HostService extends Service {
    private static final String TAG = "FakeRom", PC = "10.0.2.2";
    private static final int PORT = 5599;
    private final RemoteCallbackList<IForgeHostCallback> callbacks = new RemoteCallbackList<>();
    private Socket cmd;
    private BufferedReader in;
    private volatile int state = 0;
    private volatile long releasedUntil = 0;

    private final IForgeHost.Stub stub = new IForgeHost.Stub() {
        @Override public int getState() { return state(); }
        @Override public synchronized String[] command(String line, int timeoutMs) {
            Log.i(TAG, "command " + line);
            if (state() != 3) throw new IllegalStateException("not connected");
            try {
                if (cmd == null) { cmd = new Socket(PC, PORT); in = new BufferedReader(new InputStreamReader(cmd.getInputStream())); }
                cmd.setSoTimeout(timeoutMs + 1000);
                OutputStream o = cmd.getOutputStream();
                o.write((line + "\n").getBytes()); o.flush();
                List<String> out = new ArrayList<>();
                for (String l; (l = in.readLine()) != null && !l.equals("."); ) out.add(l);
                return out.toArray(new String[0]);
            } catch (Exception e) { Log.w(TAG, "command", e); cmd = null; return new String[0]; }
        }
        @Override public void registerCallback(IForgeHostCallback cb) throws RemoteException { callbacks.register(cb); cb.onState(state()); }
        @Override public void unregisterCallback(IForgeHostCallback cb) { callbacks.unregister(cb); }
        @Override public boolean releasePort(int seconds) {
            Log.i(TAG, "releasePort " + seconds);
            releasedUntil = seconds <= 1 ? 0 : System.currentTimeMillis() + seconds * 1000L;
            tell(state());
            return true;
        }
    };

    private int state() { return System.currentTimeMillis() < releasedUntil ? 1 : state; }

    private synchronized void tell(int s) {
        int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) try { callbacks.getBroadcastItem(i).onState(s); } catch (RemoteException ignored) {}
        callbacks.finishBroadcast();
    }

    private synchronized void event(String l) {
        int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) try { callbacks.getBroadcastItem(i).onEvent(l); } catch (RemoteException ignored) {}
        callbacks.finishBroadcast();
    }

    @Override public void onCreate() {
        new Thread(() -> {
            while (true) {
                try (Socket s = new Socket(PC, PORT)) {
                    s.getOutputStream().write("EVENTS\n".getBytes());
                    BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
                    state = 3; tell(state());
                    for (String l; (l = r.readLine()) != null; ) event(l);
                } catch (Exception e) { Log.w(TAG, "events: " + e); }
                state = 0; tell(0);
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }).start();
    }

    @Override public IBinder onBind(Intent i) { return stub; }
}
