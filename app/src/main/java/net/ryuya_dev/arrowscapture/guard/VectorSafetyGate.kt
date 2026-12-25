package net.ryuya_dev.arrowscapture.guard

internal enum class VectorSafetyState { HEALTHY, NO_ROOT, RESTARTED, CONTAMINATED, UNKNOWN }

internal data class ServerGeneration(val count: Int, val elapsed: Long) {
    // M08 は完全再起動直後でも count が 2 になる。
    val indicatesRestart get() = count >= 3 || elapsed >= 300_000L

    companion object {
        // Android の共有プロパティ領域だけを参照する。読めない場合も外部コマンドは使わない。
        private val getter by lazy {
            runCatching {
                Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            }.getOrNull()
        }

        fun current(): ServerGeneration? = runCatching {
            val get = getter ?: return null
            fun read(key: String) = get.invoke(null, "sys.system_server.start_$key") as String
            val count = read("count")
            val elapsed = read("elapsed")
            if (count != read("count") || elapsed != read("elapsed")) return null
            ServerGeneration(count.toInt(), elapsed.toLong()).takeIf { it.count >= 0 && it.elapsed > 0 }
        }.getOrNull()
    }
}

internal data class DaemonGeneration(val boot: String, val pid: Int, val start: Long)

internal data class VectorInspection(
    val state: VectorSafetyState,
    val daemon: DaemonGeneration? = null,
    val server: ServerGeneration? = null,
    val checkedAt: Long = 0,
    val boot: String? = daemon?.boot,
    val restarted: Boolean = false,
) {
    val allowsActions get() = server != null && when (state) {
        VectorSafetyState.HEALTHY -> daemon != null
        VectorSafetyState.NO_ROOT -> !restarted && !server.indicatesRestart
        else -> false
    }

    fun isFresh(now: Long) = allowsActions && checkedAt >= checkNotNull(server).elapsed &&
        now - checkedAt in 0..VectorSafetyGate.PROOF_MILLIS

    // 正常な FD 検査の後も、権限喪失時に再起動の記録を忘れない。
    fun encode() = listOf(
        state.name, boot, daemon?.pid, daemon?.start, server?.count, server?.elapsed, checkedAt,
    ).joinToString(" ") + if (restarted) " restarted" else ""

    companion object {
        val unknown = VectorInspection(VectorSafetyState.UNKNOWN)
        private val bootId = Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        // 読み取りが制限されたプロセスでは、ID 不明を理由に汚染を解除しない。
        val kernelBootId by lazy {
            runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
                .getOrNull()?.takeIf(bootId::matches)
        }
        private val stat = Regex("[0-9]+:[1-9][0-9]*:[1-9][0-9]*")
        private val sha = Regex("[a-f0-9]{64}")

        private fun parse(fields: List<String>, time: Long): VectorInspection {
            val state = VectorSafetyState.valueOf(fields[0])
            require(state == VectorSafetyState.HEALTHY || state == VectorSafetyState.CONTAMINATED)
            val daemon = DaemonGeneration(fields[1], fields[2].toInt(), fields[3].toLong())
            val server = ServerGeneration(fields[4].toInt(), fields[5].toLong())
            require(bootId.matches(daemon.boot) && daemon.pid > 0 && daemon.start > 0)
            require(server.count >= 0 && server.elapsed > 0 && time >= server.elapsed)
            return VectorInspection(state, daemon, server, time)
        }

        fun decode(value: String?): VectorInspection = runCatching {
            val fields = checkNotNull(value).split(' ')
            val restarted = fields.size == 8 && fields.last() == "restarted"
            require(fields.size == 7 || restarted)
            val time = fields[6].toLong()
            val state = VectorSafetyState.valueOf(fields[0])
            if (state == VectorSafetyState.HEALTHY || state == VectorSafetyState.CONTAMINATED)
                return parse(fields, time).copy(restarted = restarted)
            require(fields[2] == "null" && fields[3] == "null")
            val boot = fields[1].takeUnless { it == "null" }
            require(boot == null || bootId.matches(boot))
            val server = ServerGeneration(fields[4].toInt(), fields[5].toLong())
            require(server.count >= 0 && server.elapsed > 0)
            // 旧版は count=2 を一律に再起動とし、検査時刻を 0 で保存していた。
            if (state == VectorSafetyState.RESTARTED && time == 0L && !server.indicatesRestart)
                return unknown
            require(time >= server.elapsed || state == VectorSafetyState.RESTARTED && time == 0L)
            VectorInspection(state, null, server, time, boot, restarted)
        }.getOrDefault(unknown)

        fun fromProbe(output: String, exit: Int, now: Long): VectorInspection = runCatching {
            val fields = output.trim().split(' ')
            val result = parse(fields, now)
            val contaminated = result.state == VectorSafetyState.CONTAMINATED
            require(exit == if (contaminated) 2 else 0)
            if (fields.size == 7) require(contaminated && fields.last() == "latched")
            else {
                require(fields.size == 10 && fields[6].toInt() >= 0 && fields[7].toLong() > 0)
                require(stat.matches(fields[8]) && sha.matches(fields[9]))
            }
            result
        }.getOrDefault(unknown)
    }
}

/** 汚染はカーネルの起動単位で保持し、稼働監視やクラッシュ保護から独立させる。 */
internal class VectorSafetyGate {
    private var baseline: ServerGeneration? = null
    private var serverAvailable = false
    private var restarted = false
    private var inspected = false
    @Volatile var result = VectorInspection.unknown
        private set

    /** 保存された世代は比較に使う。過去の正常判定は新しい検査の代わりにしない。 */
    @Synchronized
    fun restore(saved: VectorInspection, boot: String?, now: Long) {
        if (saved.boot != null && boot != null && saved.boot != boot) return
        // 起動 ID を読めない場合も、稼働時間が巻き戻っていれば前回起動の記録。
        if (saved.checkedAt > now && (boot == null || saved.boot == null)) return
        val server = saved.server ?: return
        if (saved.state == VectorSafetyState.HEALTHY) {
            restarted = restarted || saved.restarted
            observe(server, boot = saved.boot)
        } else observe(server, saved)
    }

    @Synchronized
    fun observe(
        server: ServerGeneration?,
        inspection: VectorInspection? = null,
        daemon: DaemonGeneration? = inspection?.daemon,
        boot: String? = daemon?.boot ?: inspection?.boot,
    ) {
        serverAvailable = server != null
        val now = inspection?.checkedAt ?: 0L
        val previous = result
        val newBoot = boot != null && previous.boot != null && previous.boot != boot
        if (newBoot) {
            baseline = null
            restarted = false
            inspected = true
        } else if (previous.state == VectorSafetyState.CONTAMINATED) {
            // PID、開始時刻、system_server の変化だけでは解除しない。
            if (server != null) result = previous.copy(server = server,
                checkedAt = maxOf(previous.checkedAt, server.elapsed, now))
            return
        }
        if (server != null) {
            if (baseline == null) baseline = server
            if (server.indicatesRestart || baseline != server) restarted = true
        }
        if (inspection?.state == VectorSafetyState.RESTARTED || inspection?.restarted == true ||
            inspection?.server != null && server != null && inspection.server != server)
            restarted = true
        val replaced = daemon != null && previous.daemon != null && previous.daemon != daemon
        if (inspection != null || replaced) inspected = true
        val next = when {
            inspection != null && inspection.daemon == daemon -> inspection
            newBoot || replaced || inspection != null -> VectorInspection.unknown
            else -> previous
        }
        val session = boot ?: previous.boot
        val observed = server ?: baseline
        val time = maxOf(now, observed?.elapsed ?: 0L, if (newBoot) 0L else previous.checkedAt)
        result = when {
            next.state == VectorSafetyState.CONTAMINATED && next.daemon != null -> next
            next.state == VectorSafetyState.HEALTHY && server != null &&
                next.server == server && next.daemon != null ->
                next.copy(boot = next.daemon.boot, restarted = restarted)
            restarted -> VectorInspection(VectorSafetyState.RESTARTED, server = observed,
                checkedAt = time, boot = session)
            server != null && next.state == VectorSafetyState.NO_ROOT && next.server == server ->
                next.copy(boot = session)
            else -> VectorInspection(VectorSafetyState.UNKNOWN, server = observed,
                checkedAt = time, boot = session)
        }
    }

    /** 旧フックの解除前に、今回の要求に付属する検査結果と現在の世代を照合する。 */
    @Synchronized
    fun onHotReloading(
        server: ServerGeneration?, health: RuntimeHealthGuard, now: Long, encoded: String?,
    ): Boolean {
        observe(server)
        if (health.paused || result.state == VectorSafetyState.CONTAMINATED)
            return false
        if (encoded != null) {
            val proof = VectorInspection.decode(encoded)
            if (proof.state == VectorSafetyState.CONTAMINATED || proof.state == VectorSafetyState.RESTARTED) {
                observe(server, proof)
                return false
            }
            if (proof.server != server || !proof.isFresh(now)) return false
            observe(server, proof)
        }
        return permitsHostWork(health, now)
    }

    @Synchronized
    fun permitsHostWork(health: RuntimeHealthGuard, now: Long): Boolean {
        if (health.paused || !serverAvailable) return false
        return when (result.state) {
            VectorSafetyState.HEALTHY -> result.isFresh(now)
            VectorSafetyState.NO_ROOT -> result.allowsActions
            VectorSafetyState.UNKNOWN -> !inspected && !restarted
            else -> false
        }
    }

    /** 負荷で保留したリセットに限り、受理時の検査と同一の世代であることを再確認する。 */
    @Synchronized
    fun acceptsDeferredReset(proof: VectorInspection?, health: RuntimeHealthGuard): Boolean =
        !health.paused && serverAvailable && proof != null && proof == result && result.allowsActions

    companion object {
        const val KEY = "vector_fd_inspection"
        const val PROOF_MILLIS = 15_000L
    }
}
