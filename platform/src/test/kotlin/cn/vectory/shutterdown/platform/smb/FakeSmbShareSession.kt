// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.smb

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import java.io.IOException

/** In-memory SMB server fake for JVM tests: emulates the open/disposition/rename/delete semantics
 *  the adapter relies on (including replace-rename atomicity and handle-purpose access control),
 *  with status-code fault injection. Never touches the network.
 *
 *  Handle model mirrors REAL SMB object semantics (2026-11-03): a handle binds the
 *  ENTRY OBJECT it was opened on, not the name. Identity and content on a live handle stay bound to
 *  that object even when another client renames the name (the directory mapping changes, the handle
 *  does not follow it). A handle opened before a rename-away still reads the original object. */
internal class FakeSmbShareSession(
    override val volumeSerialNumber: Long = 0x1234_5678L,
    /** 2026-11-05 目录语义：工作目录（与 SmbEndpoint.directory 同口径）。open 的键 = dirPrefix+name；
     *  rename 的目标按共享根相对路径解析（含 '\' 的就是全路径，裸名是共享根下的名字）——模拟
     *  FileRenameInformation(RootDirectory=0) 的真实 SMB 行为（DiskShareSession 根因修复的回归基础）。 */
    directory: String = "",
) : SmbShareSession {

    private val dirPrefix = directory.removeSuffix("/").replace('/', '\\')
        .let { if (it.isEmpty()) "" else "$it\\" }

    /** 共享根相对路径解析：含 '\' 的名字按字面（已是全路径），裸名落到工作目录下。 */
    private fun rootRelative(path: String): String =
        if ('\\' in path) path else dirPrefix + path

    /** 多段路径逐段校验（单段规则不变：无分隔符/遍历/NUL）。 */
    private fun checkPath(path: String) = path.split('\\').forEach(SmbNames::checkComponent)

    class Entry(var bytes: ByteArray, var lwtMs: Long = 0L)

    val files = LinkedHashMap<String, Entry>()
    private var nextIndex = 0x1000L
    val indexNumbers = LinkedHashMap<String, Long>()

    /** One-shot or persistent faults per purpose, consumed in call order; also raw throwables. */
    val faultOnOpen = mutableMapOf<SmbOpenPurpose, ArrayDeque<Throwable>>()
    /** Names whose open must fail (persistent), e.g. a directory error on a share/path fault. */
    var openFailureFor: (String) -> Throwable? = { null }
    var lwtNow: Long = 0L
    val closedHandles = mutableListOf<String>()

    /** Hook invoked after the open resolved (name present, purpose granted, handle object captured)
     *  and BEFORE the caller's block runs — simulates another SMB client acting BEFORE the guards
     *  (this is an EARLY-window seam: for SmbRemoteTarget.replaceIfStill it fires before Guard 1,
     *  because the whole verify+commit sequence runs inside one READ_DELETE block). For the true
     *  post-Guard-2 / pre-commit seam use [onBeforeRenameReplace]. */
    var onOpened: (name: String, purpose: SmbOpenPurpose) -> Unit = { _, _ -> }

    /** Hook invoked inside [SmbOpenHandle.renameReplace] AFTER the caller's guards ran (Guard 1
     *  verified identity+content on the handle, Guard 2 re-read the target) and BEFORE the move is
     *  applied — the TRUE post-Guard-2/pre-commit seam (the adjudicated residual window, ruling
     * ). Use this, not [onOpened], to inject third-party action "between guard and commit". */
    var onBeforeRenameReplace: (newName: String) -> Unit = { }

    /** Objects currently held open by a WRITE-EXCLUDING purpose (READ_DELETE / OPEN_READ — mirrors
     *  DiskShareSession.shareAccessOf, which opens these without FILE_SHARE_WRITE). Models SMB
     *  share-mode write exclusion: while such a handle is open, another client's IN-PLACE write of
     *  that object fails with STATUS_SHARING_VIOLATION — the verified part cannot be mutated
     *  between Guard 1 and the commit rename. Object liveness is decoupled from the directory
     *  mapping: a rename-away keeps the object readable through the open handle. */
    private val writeExcludedOpens = mutableListOf<Entry>()

    /** Simulates a third-party client's in-place write of [name]. REJECTED with
     *  STATUS_SHARING_VIOLATION while our READ_DELETE/OPEN_READ handle holds that object open
     *  (write-excluding share mode) — use this, never a direct map edit, to model concurrent writers. */
    fun thirdPartyWrite(name: String, newBytes: ByteArray) {
        val entry = files.getValue(name)
        if (writeExcludedOpens.any { it === entry }) throw smbStatus(NtStatus.STATUS_SHARING_VIOLATION)
        entry.bytes = newBytes.copyOf()
        entry.lwtMs = lwtNow
    }

    /** Hook invoked inside [SmbOpenHandle.renameReplace] AFTER the replace-rename has been applied —
     *  simulates the SET_INFO rename reaching the server but the ACK being lost (connection drop): the
     *  platform layer sees an error although the target was already overwritten. */
    var loseRenameReplaceAck: Boolean = false

    fun seed(name: String, bytes: ByteArray, lwtMs: Long = 0L) {
        files[name] = Entry(bytes, lwtMs)
        indexNumbers[name] = nextIndex++
    }

    fun failNext(purpose: SmbOpenPurpose, error: Throwable) {
        faultOnOpen.getOrPut(purpose) { ArrayDeque() }.add(error)
    }

    override fun <T> useOpen(name: String, purpose: SmbOpenPurpose, block: (SmbOpenHandle) -> T): T {
        SmbNames.checkComponent(name)
        val key = dirPrefix + name   // open 相对工作目录；存储键为共享根相对路径
        faultOnOpen[purpose]?.removeFirstOrNull()?.let { throw it }
        openFailureFor(name)?.let { throw it }
        when (purpose) {
            SmbOpenPurpose.CREATE_EXCLUSIVE -> {
                if (key in files) throw smbStatus(NtStatus.STATUS_OBJECT_NAME_COLLISION)
                files[key] = Entry(ByteArray(0), lwtNow)
                indexNumbers[key] = nextIndex++
            }
            else -> if (key !in files) throw smbStatus(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)
        }
        // object binding captured at open resolution — later renames of the name do not move the handle
        val entry = files.getValue(key)
        val index = indexNumbers.getValue(key)
        onOpened(name, purpose)
        if (purpose != SmbOpenPurpose.CREATE_EXCLUSIVE && files.values.none { it === entry }) {
            // the hook DELETED the object itself during the open window (object death: NO mapping
            // anywhere holds this Entry) — model as the server reporting absence. A rename-away keeps
            // the object alive under another name and must NOT fail here: directory-mapping loss is
            // NOT object death, a live handle still reads the object.
            throw smbStatus(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)
        }
        val writeExcluded = purpose == SmbOpenPurpose.READ_DELETE || purpose == SmbOpenPurpose.OPEN_READ
        if (writeExcluded) writeExcludedOpens.add(entry)
        return try {
            block(Handle(name, key, entry, index, purpose))
        } finally {
            if (writeExcluded) writeExcludedOpens.remove(entry)
            closedHandles.add(name)
        }
    }

    fun smbStatus(status: NtStatus) = SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null, null)

    /** Test-side raw move (no purpose checks) for simulating third-party client renames. */
    fun renameRaw(from: String, to: String) {
        files[to] = files.remove(from)!!
        indexNumbers[to] = indexNumbers.remove(from)!!
    }

    override fun close() {}

    private fun rebindName(name: String, entry: Entry, index: Long) {
        // drop every existing mapping of this object (old name may already have been renamed away)
        files.entries.removeAll { it.value === entry }
        indexNumbers.entries.removeAll { it.value == index }
        files[name] = entry
        indexNumbers[name] = index
    }

    /** One SMB2 CREATE handle bound to the object (entry + index) it was opened on. [key] is the
     *  share-root-relative path this handle was opened under. */
    private inner class Handle(
        private val name: String,
        private val key: String,
        private val entry: Entry,
        private val index: Long,
        private val purpose: SmbOpenPurpose,
    ) : SmbOpenHandle {
        override fun writeAll(bytes: ByteArray, onProgress: (Double) -> Unit) {
            check(purpose == SmbOpenPurpose.CREATE_EXCLUSIVE) { "write on non-create handle" }
            entry.bytes = bytes.copyOf()
            if (bytes.isNotEmpty()) onProgress(1.0)
        }

        override fun flush() { /* in-memory: nothing to do */ }

        override fun queryObjectIdentity(): SmbObjectIdentity =
            SmbObjectIdentity(index, entry.bytes.size.toLong(), entry.lwtMs)

        override fun readAll(): ByteArray {
            check(purpose == SmbOpenPurpose.OPEN_READ || purpose == SmbOpenPurpose.READ_DELETE) {
                "content read on non-read handle"
            }
            return entry.bytes.copyOf()
        }

        override fun renameNoReplace(newName: String) {
            check(purpose == SmbOpenPurpose.READ_DELETE) { "rename on non-delete handle" }
            checkPath(newName)
            // FileRenameInformation(RootDirectory=0)：目标是共享根相对路径（真实 SMB 语义）
            val target = rootRelative(newName)
            if (target in files) throw smbStatus(NtStatus.STATUS_OBJECT_NAME_COLLISION)
            rebindName(target, entry, index)
        }

        /** Server-atomic replace-rename: the new object fully supersedes whatever held [newName]
         *  (index number travels with the object — SMB object id semantics, see DiskShareSession KDoc).
         *  [loseRenameReplaceAck] throws AFTER the move: the rename committed, the ACK was lost. */
        override fun renameReplace(newName: String) {
            check(purpose == SmbOpenPurpose.OPEN_DELETE || purpose == SmbOpenPurpose.READ_DELETE) {
                "replace-rename on non-delete handle"
            }
            checkPath(newName)
            val target = rootRelative(newName)
            // TRUE post-Guard-2/pre-commit seam: the caller verified on THIS handle and re-read the
            // target already; the move has not been applied yet (adjudicated residual window).
            onBeforeRenameReplace(newName)
            files.remove(target)
            indexNumbers.remove(target)
            rebindName(target, entry, index)
            if (loseRenameReplaceAck) {
                loseRenameReplaceAck = false
                throw IOException("replace ack lost (rename committed server-side)")
            }
        }

        override fun markDeleteOnClose() {
            check(purpose == SmbOpenPurpose.OPEN_DELETE) { "delete on non-delete handle" }
            files.entries.removeAll { it.value === entry }
            indexNumbers.entries.removeAll { it.value == index }
        }

        override fun close() {}
    }
}
