package com.tubetoast.tether

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.file
import com.github.ajalt.clikt.parameters.types.int
import com.tubetoast.tether.config.DeviceNameStore
import com.tubetoast.tether.config.EphemeralDeviceNamePersistence
import com.tubetoast.tether.di.CliAppContainer
import com.tubetoast.tether.di.DefaultDesktopAppConfig
import com.tubetoast.tether.logging.initCliLogging
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.ByteFormatting
import com.tubetoast.tether.transfer.JvmPathFileSource
import com.tubetoast.tether.transfer.PeerTransferEngine
import com.tubetoast.tether.transfer.PeerTransferEngineRegistry
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.toPeerIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

sealed class CliBatchResult {
    data object AllSent : CliBatchResult()

    data object Partial : CliBatchResult()

    data object Failed : CliBatchResult()

    data object Cancelled : CliBatchResult()
}

fun CliBatchResult.toExitCode(): Int = when (this) {
    CliBatchResult.AllSent -> 0
    CliBatchResult.Partial -> 1
    CliBatchResult.Failed -> 2
    CliBatchResult.Cancelled -> 130
}

private fun PeerTransferState.isTerminal(): Boolean = this is PeerTransferState.Sent ||
    this is PeerTransferState.Error ||
    this is PeerTransferState.Cancelled

class TetherCommand :
    CliktCommand(
        name = "tether",
        help = "Tether debug runner — local peer-to-peer file transfer over WiFi",
        epilog = buildString {
            append("Environment:\n```\n")
            append("TETHER_LOG_DEBUG=true       Show subsystem logs (off by default).\n")
            append("-Dtether.log.debug=true     Same, via JVM system property.\n")
        },
    ) {
    private val nameOverride by option("--name", help = "Device name advertised via mDNS (persisted)")

    private val port by option("--port", help = "Ktor server port (0 = pick random free port)")
        .int()

    private val configDir by option(
        "--config-dir",
        help = "Persist device identity (name + fingerprint) in this directory so it survives restart. " +
            "Default: ephemeral per-process identity.",
    ).file()

    override fun run() = runBlocking {
        initCliLogging()

        val activeEngineRef = AtomicReference<PeerTransferEngine?>(null)

        val dir = configDir
        var ephemeralTempDir: java.io.File? = null
        val container: CliAppContainer
        val transferOutput: CliTransferOutput
        try {
            container = CliAppContainer(
                if (dir != null) {
                    if (!isUsableConfigDir(dir)) {
                        echo("ERROR: --config-dir is not a writable directory: ${dir.absolutePath}", err = true)
                        throw ProgramResult(1)
                    }
                    DefaultDesktopAppConfig(port = port ?: 0, configDir = dir)
                } else {
                    val tempDir = Files.createTempDirectory("tether-cli").toFile()
                    ephemeralTempDir = tempDir
                    DefaultDesktopAppConfig(
                        port = port ?: 0,
                        configDir = tempDir,
                        namePersistenceOverride = EphemeralDeviceNamePersistence(),
                    )
                },
            )

            container.nameStore.init()
            nameOverride?.let { name ->
                container.nameStore.setName(name).getOrElse { e ->
                    echo("ERROR: invalid --name: ${e.message}", err = true)
                    throw ProgramResult(1)
                }
            }
            val deviceName = container.nameStore.name.first()

            echo("=== Tether debug runner ===")
            echo("device : $deviceName")

            transferOutput = container.transferOutput
            launch(start = CoroutineStart.UNDISPATCHED) {
                container.inboundUpdates.events.collect(transferOutput::receive)
            }
            val handle = try {
                container.startBackendOrFail()
            } catch (e: BackendStartException.FileServer) {
                echo("ERROR: Could not start FileServer on port ${port ?: 0} — ${e.cause?.message}", err = true)
                echo("Tip: use --port 0 to auto-select a free port.", err = true)
                throw ProgramResult(1)
            } catch (e: BackendStartException.Mdns) {
                echo("ERROR: Could not start mDNS — ${e.cause?.message}", err = true)
                throw ProgramResult(1)
            }
            echo("port   : ${handle.port}")
            echo("FileServer started  →  http://localhost:${handle.port}/health")
            echo("mDNS started → advertising '$deviceName' on port ${handle.port}\n")

            container.healthMonitor.start(container.appScope)
            echo("health monitor started → probing discovered peers for reachability\n")

            registerShutdownHook(
                handle = handle,
                onCancel = {
                    container.healthMonitor.stop()
                    activeEngineRef.get()?.onCancel()
                },
                afterClose = { ephemeralTempDir?.deleteRecursively() },
            )
        } catch (e: Throwable) {
            ephemeralTempDir?.deleteRecursively()
            throw e
        }

        val discovery = container.mdnsDiscovery
        launch {
            discovery.discoveredDevices
                .map { peersIds(it) }
                .distinctUntilChanged()
                .collect { ids -> transferOutput.line("[peers] $ids") }
        }

        val cliScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        echo(
            "Commands: send <peer-name> <path>..., retry <peer-name>, cancel [peer-name], list, name <new-name>, quit",
        )
        echo("  Use cancel to stop a single incoming transfer, or cancel \"My Peer\" to choose a sender.")
        echo("  Tip: use quotes for names/paths with spaces — send \"My Peer\" \"/my path/file.txt\"")

        var outgoing: Deferred<CliBatchResult>? = null
        var running = true
        while (running) {
            val line = try {
                withContext(Dispatchers.IO) { readLine()?.trim() }
            } catch (_: java.nio.charset.MalformedInputException) {
                continue
            } ?: break
            val tokens = parseTokens(line)
            when (val command = tokens.firstOrNull()?.lowercase()) {
                "", null -> continue
                "list" -> {
                    val peers = discovery.discoveredDevices.value
                    if (peers.isEmpty()) {
                        transferOutput.line("[list] no peers found")
                    } else {
                        peers.forEach { transferOutput.line("[list] ${it.name}  (${it.host}:${it.port})") }
                    }
                }
                "name" -> {
                    val arg = tokens.drop(1).joinToString(" ")
                    cliScope.launch { handleName(container.nameStore, arg, transferOutput::line) }
                }
                "cancel" -> {
                    if (tokens.size > 2 || (tokens.size == 1 && line != tokens.first())) {
                        transferOutput.line("usage: cancel [peer-name]")
                        continue
                    }
                    handleCancel(container.peerTransferEngineRegistry, transferOutput, tokens.getOrNull(1))
                }
                "send", "retry" -> {
                    if (command == "send" && tokens.size < 3) {
                        transferOutput.line("usage: send <peer-name> <path> [path2 ...]")
                        continue
                    }
                    if (tokens.size < 2) {
                        transferOutput.line("usage: retry <peer-name>")
                        continue
                    }
                    val previous = outgoing
                    outgoing = async {
                        previous?.join()
                        if (command == "send") {
                            handleSend(
                                engineRegistry = container.peerTransferEngineRegistry,
                                peers = discovery.discoveredDevices.value,
                                peerName = tokens[1],
                                paths = tokens.drop(2).map { Path.of(it) },
                                output = transferOutput,
                                onActiveEngine = activeEngineRef::set,
                            )
                        } else {
                            handleRetry(
                                engineRegistry = container.peerTransferEngineRegistry,
                                peers = discovery.discoveredDevices.value,
                                peerName = tokens[1],
                                output = transferOutput,
                                onActiveEngine = activeEngineRef::set,
                            )
                        }
                    }
                }
                "quit" -> running = false
                else -> transferOutput.line(
                    "unknown command: '${tokens[0]}'. Available: send, retry, cancel, list, name, quit.",
                )
            }
        }
        throw ProgramResult(outgoing?.await()?.toExitCode() ?: 0)
    }
}

suspend fun handleCancel(
    engineRegistry: PeerTransferEngineRegistry,
    output: CliTransferOutput,
    peerName: String?,
) {
    val matches = engineRegistry.engines.value.filter { (peer, engine) ->
        engine.isReceiving && (peerName == null || output.senderName(peer) == peerName)
    }
    when {
        matches.size > 1 && peerName == null -> output.line(
            "[cancel] Multiple incoming transfers. Use cancel <peer-name>.",
        )
        matches.size > 1 -> output.line("[cancel] Multiple senders named '$peerName'. Nothing cancelled.")
        matches.values.singleOrNull()?.cancelInbound() != true -> {
            val from = peerName?.let { " from '$it'" }.orEmpty()
            output.line("[cancel] No incoming transfer$from.")
        }
    }
}

suspend fun handleSend(
    engineRegistry: PeerTransferEngineRegistry,
    peers: List<Device>,
    peerName: String,
    paths: List<Path>,
    output: CliTransferOutput,
    errorOutput: (String) -> Unit = System.err::println,
    onActiveEngine: (PeerTransferEngine?) -> Unit = {},
    timeSource: TimeSource = TimeSource.Monotonic,
): CliBatchResult {
    val matching = peers.filter { it.name == peerName }
    if (matching.isEmpty()) {
        output.line("[send] ERROR: peer '$peerName' not found. Use 'list' to see known peers.")
        return CliBatchResult.Failed
    }
    if (matching.size > 1) {
        errorOutput("WARN: multiple peers named '$peerName', using first")
    }
    val peer = matching.first()

    val missing = paths.filter { !it.exists() }
    if (missing.isNotEmpty()) {
        missing.forEach { output.line("[send] ERROR: file not found: $it") }
        return CliBatchResult.Failed
    }

    val sources = paths.map { JvmPathFileSource(it) }
    val engine = engineRegistry.engineFor(peer.toPeerIdentity())
    engine.onDismiss()
    if (!engine.startOutbound(sources)) {
        output.line("[send] ERROR: peer '$peerName' is busy")
        return CliBatchResult.Failed
    }
    onActiveEngine(engine)
    return try {
        collectUntilTerminal(engine.state, output, timeSource)
    } finally {
        onActiveEngine(null)
    }
}

suspend fun handleRetry(
    engineRegistry: PeerTransferEngineRegistry,
    peers: List<Device>,
    peerName: String,
    output: CliTransferOutput,
    errorOutput: (String) -> Unit = System.err::println,
    onActiveEngine: (PeerTransferEngine?) -> Unit = {},
    timeSource: TimeSource = TimeSource.Monotonic,
): CliBatchResult {
    val matching = peers.filter { it.name == peerName }
    if (matching.isEmpty()) {
        output.line("[retry] ERROR: peer '$peerName' not found. Use 'list' to see known peers.")
        return CliBatchResult.Failed
    }
    if (matching.size > 1) {
        errorOutput("WARN: multiple peers named '$peerName', using first")
    }
    val peer = matching.first()
    val engine = engineRegistry.engineFor(peer.toPeerIdentity())

    val stateBefore = engine.state.value
    if (!stateBefore.isTerminal()) {
        output.line("[retry] '$peerName' has no terminal state to retry from")
        return CliBatchResult.AllSent
    }

    // Subscribe before triggering the retry so no transition is missed between the call and the collect.
    val next = coroutineScope {
        val observer = async { engine.state.first { it !== stateBefore } }
        engine.onRetryOutbound()
        withTimeoutOrNull(2.seconds) { observer.await() }.also { observer.cancel() }
    }
    if (next == null || next.isTerminal()) {
        output.line("[retry] nothing to retry on '$peerName'")
        return CliBatchResult.AllSent
    }

    onActiveEngine(engine)
    return try {
        collectUntilTerminal(engine.state, output, timeSource)
    } finally {
        onActiveEngine(null)
    }
}

suspend fun collectUntilTerminal(
    states: StateFlow<PeerTransferState>,
    output: CliTransferOutput,
    timeSource: TimeSource = TimeSource.Monotonic,
): CliBatchResult {
    var lastState: PeerTransferState? = null
    var lastProgressMark: TimeMark? = null
    val terminal = states.first { state ->
        renderStateTransition(lastState, state, output::line)
        if (state is PeerTransferState.ActiveOutbound.Sending) {
            val mark = lastProgressMark
            if (mark == null || mark.elapsedNow() >= 500.milliseconds) {
                output.progress(formatSendProgress(state))
                lastProgressMark = timeSource.markNow()
            }
        }
        lastState = state
        state.isTerminal()
    }
    return terminalToResult(terminal)
}

fun formatSendProgress(state: PeerTransferState.ActiveOutbound.Sending): String {
    val sent = ByteFormatting.formatSize(state.sentBytes)
    val total = state.totalBytes?.let { ByteFormatting.formatSize(it) } ?: "?"
    val speed = ByteFormatting.formatSpeed(state.bytesPerSec)
    val fileLabel = "${state.currentIndex + 1}/${state.totalFiles} ${state.currentFile}"
    return "[send] $sent / $total  $speed  ($fileLabel)"
}

private fun renderStateTransition(
    prev: PeerTransferState?,
    current: PeerTransferState,
    output: (String) -> Unit,
) {
    when (current) {
        is PeerTransferState.Reconnecting -> {
            output("[send] reconnecting… ${current.remainingSeconds}s remaining")
        }
        is PeerTransferState.ActiveOutbound.Preparing,
        is PeerTransferState.ActiveOutbound.Sending,
        -> {
            val prevPerFile = (prev as? PeerTransferState.ActiveOutbound)?.perFile ?: emptyList()
            val perFile = (current as PeerTransferState.ActiveOutbound).perFile
            perFile.forEachIndexed { i, status ->
                val prevStatus = prevPerFile.getOrNull(i)
                if (prevStatus == null || prevStatus::class != status::class) {
                    output("[send] ${status.name}  ${status.label()}")
                }
            }
        }
        is PeerTransferState.Sent -> {
            if (current.partialReason != null) {
                output("[send] partial — ${current.sent}/${current.total} sent")
            } else {
                output("[send] done — ${current.sent}/${current.total} sent")
            }
        }
        is PeerTransferState.Error -> {
            output("[send] error — ${current.reason}")
        }
        is PeerTransferState.Cancelled -> {
            output("[send] cancelled — ${current.sent} sent")
        }
        else -> Unit
    }
}

private fun com.tubetoast.tether.transfer.PerFileStatus.label(): String = when (this) {
    is com.tubetoast.tether.transfer.PerFileStatus.Queued -> "queued"
    is com.tubetoast.tether.transfer.PerFileStatus.InProgress -> "in progress"
    is com.tubetoast.tether.transfer.PerFileStatus.Done -> "done"
    is com.tubetoast.tether.transfer.PerFileStatus.Failed -> "failed: $reason"
}

private fun terminalToResult(state: PeerTransferState): CliBatchResult = when (state) {
    is PeerTransferState.Sent -> if (state.partialReason == null && state.sent == state.total) {
        CliBatchResult.AllSent
    } else {
        CliBatchResult.Partial
    }
    is PeerTransferState.Error -> CliBatchResult.Failed
    is PeerTransferState.Cancelled -> CliBatchResult.Cancelled
    else -> CliBatchResult.Failed
}

suspend fun handleName(
    nameStore: DeviceNameStore,
    arg: String,
    output: (String) -> Unit = ::println,
) {
    nameStore.setName(arg).fold(
        onSuccess = { name -> output("OK name=$name") },
        onFailure = { output("ERR ${it.message}") },
    )
}

fun parseTokens(line: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    while (i < line.length) {
        when (val ch = line[i]) {
            '"', '\'' -> {
                i++
                while (i < line.length && line[i] != ch) {
                    if (line[i] == '\\' && i + 1 < line.length) {
                        current.append(line[++i])
                    } else {
                        current.append(line[i])
                    }
                    i++
                }
            }
            '\\' -> if (i + 1 < line.length) current.append(line[++i])
            ' ', '\t' -> {
                if (current.isNotEmpty()) {
                    tokens.add(current.toString())
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
        i++
    }
    if (current.isNotEmpty()) tokens.add(current.toString())
    return tokens
}

fun peersIds(peers: List<Device>): String =
    if (peers.isEmpty()) "none" else peers.joinToString(", ") { it.id }

fun isUsableConfigDir(dir: java.io.File): Boolean =
    (dir.mkdirs() || dir.isDirectory) && dir.canWrite()

fun main(args: Array<String>) = TetherCommand().main(args)
