package io.github.ahmadzmvd.catchapp

import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import io.github.ahmadzmvd.catchapp.ui.CatchViewModel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HealthInitializationTest {
    @Test fun constructionDoesNotQueryAndroidSettings() {
        val app = ApplicationProvider.getApplicationContext<CatchApplication>()
        var reads = 0
        val context = object : ContextWrapper(app) {
            override fun getContentResolver() = super.getContentResolver().also { reads++ }
            override fun getPackageManager() = super.getPackageManager().also { reads++ }
        }
        CatchViewModel(context, app.songRepository, app.preferencesRepository)
        assertEquals(0, reads)
    }
}
