package me.zhanghai.android.files.ui;

import de.psdev.licensesdialog.LicenseResolver;
import de.psdev.licensesdialog.NoticesXmlParser;
import de.psdev.licensesdialog.model.Notice;
import de.psdev.licensesdialog.model.Notices;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.RobolectricTestRunner;

import java.io.InputStream;
import java.util.List;

import me.zhanghai.android.files.R;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class LicensesDialogNoticesTest {
    @Test public void allBundledNoticesParseAndResolveTheBundledAgplText() throws Exception {
        LicenseResolver.registerLicense(new GnuAfferoGeneralPublicLicense30());
        LicenseResolver.registerLicense(new ZeroClauseBsdLicense());
        Notices notices;
        try (InputStream input = RuntimeEnvironment.getApplication().getResources().openRawResource(R.raw.licenses)) {
            notices = NoticesXmlParser.parse(input);
        }

        assertTrue(notices.getNotices().size() >= 30);
        Notice delta = notices.getNotices().stream()
                .filter(notice -> "Cryptomator Delta Vault core (adapted)".equals(notice.getName()))
                .findFirst().orElseThrow();
        assertEquals(GnuAfferoGeneralPublicLicense30.NAME, delta.getLicense().getName());
        assertTrue(delta.getLicense().getFullText(RuntimeEnvironment.getApplication())
                .contains("GNU AFFERO GENERAL PUBLIC LICENSE"));
        assertTrue(notices.getNotices().stream().anyMatch(notice -> "Cryptomator cryptolib 2.2.0".equals(notice.getName())));
        for (String component : List.of("libavif Android 1.3.0.841110fd and JNI bindings", "dav1d AVIF decoder",
                "libyuv AVIF pixel conversion", "Android NDK cpufeatures for AVIF")) {
            Notice notice = notices.getNotices().stream().filter(value -> component.equals(value.getName()))
                    .findFirst().orElseThrow();
            assertNotNull("license resolver should resolve " + component, notice.getLicense());
        }
        for (String asset : List.of("licenses/libavif.txt", "licenses/dav1d.txt", "licenses/libyuv.txt",
                "licenses/libyuv-PATENTS.txt", "licenses/NDK-cpufeatures.txt")) {
            try (InputStream input = RuntimeEnvironment.getApplication().getAssets().open(asset)) {
                assertTrue("missing bundled notice " + asset, input.read() >= 0);
            }
        }
    }
}
