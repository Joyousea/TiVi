package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected non-blank app_name", appName.isNotBlank())
  }

  @Test
  fun `appContainer exposes stable application-scoped singletons`() {
    val app = ApplicationProvider.getApplicationContext<TiviAutoApp>()
    val container = app.appContainer
    assertSame(container.repository, container.repository)
    assertSame(container.dvrStorageManager, container.dvrStorageManager)
    assertSame(container.youtubeResolver, container.youtubeResolver)
  }
}
