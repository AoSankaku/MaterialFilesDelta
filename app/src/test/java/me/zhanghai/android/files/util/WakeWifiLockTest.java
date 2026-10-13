/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Application;
import android.net.wifi.WifiManager;
import android.os.PowerManager;

import me.zhanghai.android.files.app.SystemServicesKt;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPowerManager;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = {35})
public class WakeWifiLockTest {
    @Test
    public void failedWifiAcquireReleasesTheAlreadyAcquiredCpuLock() {
        PowerManager powerManager = RuntimeEnvironment.getApplication()
                .getSystemService(PowerManager.class);
        WifiManager wifiManager = mock(WifiManager.class);
        WifiManager.WifiLock wifiLock = mock(WifiManager.WifiLock.class);
        RuntimeException failure = new IllegalStateException("Wi-Fi lock unavailable");
        when(wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "test"))
                .thenReturn(wifiLock);
        Mockito.doThrow(failure).when(wifiLock).acquire();

        PowerManager.WakeLock cpuLock;
        try (MockedStatic<SystemServicesKt> services = Mockito.mockStatic(SystemServicesKt.class)) {
            services.when(SystemServicesKt::getPowerManager).thenReturn(powerManager);
            services.when(SystemServicesKt::getWifiManager).thenReturn(wifiManager);

            WakeWifiLock lock = new WakeWifiLock("test");
            cpuLock = ShadowPowerManager.getLatestWakeLock();
            assertThrows(RuntimeException.class, () -> lock.setAcquired(true));
        }

        try {
            assertFalse("CPU wake lock must be rolled back when Wi-Fi acquire fails",
                    cpuLock.isHeld());
        } finally {
            if (cpuLock.isHeld()) {
                cpuLock.release();
            }
        }
    }
}
