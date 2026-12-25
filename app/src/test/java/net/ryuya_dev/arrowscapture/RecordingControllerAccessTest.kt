package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.hook.AudioTargetCache
import net.ryuya_dev.arrowscapture.hook.RecordingControllerAccess
import net.ryuya_dev.arrowscapture.hook.RecordingId
import org.junit.Assert.*
import org.junit.Test

class RecordingControllerAccessTest {
    private class Session(val waiting: Boolean = false) {
        fun getContentToRecord() = 1
        fun getVirtualDisplayId() = 31
        fun getTaskId() = 74
        fun isWaitingForConsent() = waiting
        fun getTargetUid() = 12500
    }

    private class Info(val ownerPackageName: String = Settings.SYSTEM_UI, val ownerUid: Int = 10001)
    private class Display(val mDisplayInfo: Info = Info(), val displayId: Int = 31)
    private open class Manager {
        val mGlobalLock = Any()
    }
    private open class Controller {
        var session: Session? = Session()
        fun getContentRecordingSessionLocked() = session
    }
    private class StandardController : Controller() {
        var mDisplayContent: Display? = Display()
    }
    private class StandardManager : Manager() {
        val mContentRecordingController = StandardController()
    }
    private class MethodController : Controller() {
        fun getDisplayContent() = Display()
    }
    private class MethodManager : Manager() {
        val mContentRecordingController = MethodController()
    }
    private class Root {
        fun getDisplayContent(id: Int) = Display(displayId = id)
    }
    private class RootManager : Manager() {
        val mContentRecordingController = Controller()
        val mRoot = Root()
    }
    private class UnsupportedManager : Manager() {
        val mContentRecordingController = Controller()
    }

    @Test
    fun methodFieldAndRootLookupRequireTheSameOwnerAndRecording() {
        for (manager in listOf(StandardManager(), MethodManager(), RootManager())) {
            val access = RecordingControllerAccess(manager.javaClass)
            val target = checkNotNull(access.current(manager, AudioTargetCache()))
            assertEquals(12500, target.resolve(RecordingId(31, 74), 10001))
            assertNull(target.resolve(RecordingId(31, 74), 10002))
            assertNull(target.resolve(RecordingId(32, 74), 10001))
            assertNull(target.resolve(RecordingId(31, 75), 10001))
        }
    }

    @Test
    fun incompatibleRomIsRejectedDuringResolution() {
        assertThrows(IllegalArgumentException::class.java) {
            RecordingControllerAccess(UnsupportedManager::class.java)
        }
    }

    @Test
    fun absentDisplayPendingConsentAndDifferentOwnerFailClosed() {
        val manager = StandardManager()
        val access = RecordingControllerAccess(manager.javaClass)
        val cache = AudioTargetCache()
        val controller = manager.mContentRecordingController
        controller.mDisplayContent = null
        assertNull(access.current(manager, cache))
        controller.mDisplayContent = Display(Info("other"))
        assertNull(access.current(manager, cache))
        controller.mDisplayContent = Display(displayId = 32)
        assertNull(access.current(manager, cache))
        controller.mDisplayContent = Display()
        controller.session = Session(waiting = true)
        assertNull(access.current(manager, cache))
        controller.session = Session()
        assertNotNull(access.current(manager, cache))
        controller.session = null
        assertNull(access.current(manager, cache))
    }
}
