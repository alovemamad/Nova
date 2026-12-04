package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExampleRobolectricTest {

  @Test
  fun `app_name stays English Nova in default locale`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected English app_name starting with Nova, got $appName", appName.startsWith("Nova"))
  }

  @Test
  @Config(sdk = [33], qualifiers = "fa")
  fun `app_name stays English Nova even in Persian locale`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected English app_name starting with Nova in fa locale, got $appName", appName.startsWith("Nova"))
  }
}
