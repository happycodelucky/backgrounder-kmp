package com.happycodelucky.backgrounder.android

import com.happycodelucky.appcontext.testing.withUnsetAppContext
import com.happycodelucky.backgrounder.BackgroundTaskManager
import com.happycodelucky.backgrounder.SharedBackgroundTaskManager
import com.happycodelucky.backgrounder.shared
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** When `AppContext` is not initialized, accessing `shared` on Android must explain what to do. */
class SharedBackgroundTaskManagerAndroidTest {
    @AfterTest
    fun tearDown() = SharedBackgroundTaskManager.resetForTests()

    @Test
    fun unconfiguredSharedExplainsFixes() {
        withUnsetAppContext {
            val error = assertFailsWith<IllegalStateException> { BackgroundTaskManager.shared }
            val message = error.message.orEmpty()
            assertTrue(message.contains("InitializationProvider"), message)
            assertTrue(message.contains("AppContext.install(application)"), message)
            assertTrue(message.contains("BackgroundTaskManager.configure(application)"), message)
        }
    }
}
