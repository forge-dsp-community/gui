package fake.gps;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.SystemClock;
import android.util.Log;

/** One fix of the GPS receiver with a speed (gui#49): am broadcast -n fake.gps/.Fix --ef ms 13.9.
 *  The receiver of the emulator gives none in this image. */
public class Fix extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        String gps = LocationManager.GPS_PROVIDER;
        try {
            if (i.getBooleanExtra("start", false)) {
                lm.addTestProvider(gps, false, true, false, false, true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
                lm.setTestProviderEnabled(gps, true);
                return;
            }
            Location l = new Location(gps);
            l.setLatitude(50); l.setLongitude(8); l.setAccuracy(5); l.setAltitude(200);
            l.setSpeed(i.getFloatExtra("ms", 0));
            l.setTime(System.currentTimeMillis()); l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            lm.setTestProviderLocation(gps, l);
        } catch (Exception e) { Log.w("FakeGps", e); }
    }
}
