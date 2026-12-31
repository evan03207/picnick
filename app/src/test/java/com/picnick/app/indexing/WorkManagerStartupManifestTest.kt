package com.picnick.app.indexing

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import com.picnick.app.PicnickApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * On a device WorkManager is initialised by androidx.startup before any Activity runs. Robolectric
 * does not start that provider, so tests that open MainActivity initialise WorkManager themselves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkManagerStartupManifestTest {

    @Test
    fun mergedManifest_keepsAutomaticWorkManagerInitialisation() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val provider = app.packageManager.getProviderInfo(
            ComponentName(app, "androidx.startup.InitializationProvider"),
            PackageManager.GET_META_DATA
        )
        assertEquals("androidx.startup", provider.metaData.getString("androidx.work.WorkManagerInitializer"))
        assertFalse(
            "On-demand configuration would require removing the automatic initialiser",
            Configuration.Provider::class.java.isAssignableFrom(PicnickApp::class.java)
        )
    }
}
