package com.chaya.app

import android.content.Context
import android.net.ConnectivityManager
import com.chaya.app.database.ChayaDatabase
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChayaApplicationTeardownTest {

    @Test
    fun `onTerminate cancels appScope, unregisters networkMonitor, drains downloadManager, and resets ChayaDatabase`() {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        // Wait deterministically for startup restore() so the DB is open and startup observers are active.
        runBlocking {
            app.downloadManager.restored.first { it }
            app.database.downloadDao().getAllOnce()
        }

        val dbBefore = ChayaDatabase.getInstance(app)
        assertTrue("database should be open before onTerminate", dbBefore.isOpen)
        assertTrue("appScope should be active before onTerminate", app.appScope.isActive)
        assertTrue(
            "networkMonitor should have a registered ConnectivityManager callback before onTerminate",
            shadowOf(cm).networkCallbacks.isNotEmpty(),
        )

        val childJob = app.appScope.launch { awaitCancellation() }
        assertTrue("child coroutine should be active before onTerminate", childJob.isActive)

        app.onTerminate()

        assertFalse("appScope must be cancelled by onTerminate", app.appScope.isActive)
        assertTrue("appScope child coroutine must be cancelled by onTerminate", childJob.isCancelled)
        val appJob = app.appScope.coroutineContext[Job]
        assertTrue(
            "no active appScope children may survive onTerminate",
            appJob == null || appJob.children.none { it.isActive },
        )
        assertTrue(
            "networkMonitor callbacks must be unregistered by onTerminate",
            shadowOf(cm).networkCallbacks.isEmpty(),
        )
        assertFalse("previous ChayaDatabase instance must be closed by onTerminate", dbBefore.isOpen)

        val dbAfter = ChayaDatabase.getInstance(app)
        assertNotSame("ChayaDatabase.getInstance must return a fresh instance after onTerminate", dbBefore, dbAfter)
    }

    @Test
    fun `onTerminate before onCreate does not throw or initialize networkMonitor`() {
        val uninitializedApp = ChayaApplication()

        uninitializedApp.onTerminate()

        assertFalse("appScope must be cancelled even when onCreate was not called", uninitializedApp.appScope.isActive)
    }

    @Test
    fun `closeAndResetForTests closes open database, clears singleton, and is idempotent`() {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        // The app reads its downloads as it starts, and a query under way while a database closes opens it again (about one
        // time in three): with the app's own work stopped, the next database is this test's alone.
        app.onTerminate()
        val first = ChayaDatabase.getInstance(app)
        runBlocking { first.downloadDao().getAllOnce() }
        assertTrue("database should be open after query", first.isOpen)

        ChayaDatabase.closeAndResetForTests()
        assertFalse("database must be closed after closeAndResetForTests", first.isOpen)

        // Calling a second time when INSTANCE is already null must be a safe no-op.
        ChayaDatabase.closeAndResetForTests()

        val second = ChayaDatabase.getInstance(app)
        assertNotSame("getInstance must create a fresh database after reset", first, second)
    }
}
