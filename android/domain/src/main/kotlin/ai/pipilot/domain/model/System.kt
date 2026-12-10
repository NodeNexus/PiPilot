package ai.pipilot.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Full telemetry snapshot (`GET /system/snapshot`, WS topic `system.metrics`). */
@Serializable
data class Snapshot(
    val ts: Long = 0,
    val system: SystemInfo? = null,
    val cpu: CpuStats? = null,
    val memory: MemoryStats? = null,
    val thermal: ThermalStats? = null,
    val storage: StorageStats? = null,
    val network: NetworkStats? = null,
    val summary: Summary = Summary(),
)

@Serializable
data class Summary(
    val cpuPercent: Double? = null,
    val memUsedPercent: Double? = null,
    val tempC: Double? = null,
    val rootDiskUsedPercent: Double? = null,
    val netRxBps: Double? = null,
    val netTxBps: Double? = null,
)

@Serializable
data class OsInfo(val prettyName: String? = null, val id: String? = null, val versionId: String? = null, val codename: String? = null)

@Serializable
data class SystemInfo(
    val hostname: String? = null,
    val arch: String? = null,
    val kernel: String? = null,
    val os: OsInfo? = null,
    val board: String? = null,
    val cpuModel: String? = null,
    val cpuCores: Int? = null,
    val uptimeSec: Double? = null,
    val bootTime: Long? = null,
    val processes: Int? = null,
)

@Serializable
data class LoadAvg(val load1: Double = 0.0, val load5: Double = 0.0, val load15: Double = 0.0, val runnable: Int? = null, val threads: Int? = null)

@Serializable
data class CoreStat(val core: Int, val usagePercent: Double? = null, val mhz: Double? = null)

@Serializable
data class CpuStats(
    val model: String? = null,
    val cores: Int = 0,
    val usagePercent: Double? = null,
    val perCore: List<CoreStat> = emptyList(),
    val iowaitPercent: Double? = null,
    val load: LoadAvg? = null,
)

@Serializable
data class SwapStats(val total: Long = 0, val free: Long = 0, val used: Long = 0)

@Serializable
data class MemoryStats(
    val total: Long = 0,
    val free: Long = 0,
    val available: Long = 0,
    val used: Long = 0,
    val buffers: Long = 0,
    val cached: Long = 0,
    val usedPercent: Double = 0.0,
    val swap: SwapStats = SwapStats(),
)

@Serializable
data class ThermalZone(val zone: String, val type: String? = null, val celsius: Double? = null)

@Serializable
data class Throttling(
    val raw: String? = null,
    val underVoltageNow: Boolean = false,
    val freqCappedNow: Boolean = false,
    val throttledNow: Boolean = false,
    val softTempLimitNow: Boolean = false,
    val underVoltageOccurred: Boolean = false,
    val freqCappedOccurred: Boolean = false,
    val throttledOccurred: Boolean = false,
    val softTempLimitOccurred: Boolean = false,
)

@Serializable
data class ThermalStats(val cpuCelsius: Double? = null, val zones: List<ThermalZone> = emptyList(), val throttling: Throttling? = null)

@Serializable
data class Filesystem(
    val device: String? = null,
    val mountpoint: String,
    val fstype: String? = null,
    val readOnly: Boolean = false,
    val total: Long? = null,
    val used: Long? = null,
    val available: Long? = null,
    val usedPercent: Double? = null,
)

@Serializable
data class DiskIo(val device: String, val readBps: Double? = null, val writeBps: Double? = null)

@Serializable
data class StorageStats(val filesystems: List<Filesystem> = emptyList(), val io: List<DiskIo> = emptyList(), val health: String? = null)

@Serializable
data class Address(val family: String? = null, val address: String, val cidr: String? = null)

@Serializable
data class NetInterface(
    val name: String,
    val addresses: List<Address> = emptyList(),
    val operstate: String? = null,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val rxErrors: Long = 0,
    val txErrors: Long = 0,
    val rxBps: Double? = null,
    val txBps: Double? = null,
)

@Serializable
data class NetTotals(val rxBps: Double? = null, val txBps: Double? = null)

@Serializable
data class NetworkStats(
    val hasDefaultRoute: Boolean? = null,
    val tailscaleUp: Boolean? = null,
    val interfaces: List<NetInterface> = emptyList(),
    val totals: NetTotals? = null,
)

/** One row of `GET /system/metrics/history` (minute resolution). */
@Serializable
data class MetricPoint(
    val ts: Long,
    @SerialName("cpu_pct") val cpuPct: Double? = null,
    val load1: Double? = null,
    @SerialName("mem_used") val memUsed: Long? = null,
    @SerialName("mem_total") val memTotal: Long? = null,
    @SerialName("swap_used") val swapUsed: Long? = null,
    @SerialName("temp_c") val tempC: Double? = null,
    @SerialName("disk_used_pct") val diskUsedPct: Double? = null,
    @SerialName("net_rx_bps") val netRxBps: Double? = null,
    @SerialName("net_tx_bps") val netTxBps: Double? = null,
) {
    val memPct: Double? get() = if (memUsed != null && memTotal != null && memTotal > 0) memUsed * 100.0 / memTotal else null
}

@Serializable
data class ProcessInfo(
    val pid: Int,
    val ppid: Int? = null,
    val name: String,
    val state: String? = null,
    val threads: Int? = null,
    val rssBytes: Long = 0,
    val uid: Int? = null,
    val user: String? = null,
    val startTime: Long? = null,
    val command: String? = null,
    val cpuPercent: Double? = null,
)

@Serializable
data class ProcessList(val total: Int = 0, val processes: List<ProcessInfo> = emptyList())

@Serializable
data class ListeningPort(
    val proto: String,
    val address: String,
    val port: Int,
    val state: String? = null,
    val uid: Int? = null,
    val user: String? = null,
)

@Serializable
data class TailscaleSelf(val hostName: String? = null, val dnsName: String? = null, val ips: List<String> = emptyList(), val online: Boolean? = null)

@Serializable
data class PeerCount(val total: Int = 0, val online: Int = 0)

@Serializable
data class TailscaleStatus(
    val available: Boolean = false,
    val backendState: String? = null,
    val version: String? = null,
    val self: TailscaleSelf? = null,
    val tailnet: String? = null,
    val magicDnsSuffix: String? = null,
    val peers: PeerCount? = null,
    val error: String? = null,
)

@Serializable
data class NetworkOverview(
    val hasDefaultRoute: Boolean? = null,
    val tailscaleUp: Boolean? = null,
    val interfaces: List<NetInterface> = emptyList(),
    val totals: NetTotals? = null,
    val tailscale: TailscaleStatus = TailscaleStatus(),
    val listening: List<ListeningPort> = emptyList(),
)

@Serializable
data class Health(val status: String, val version: String? = null, val uptimeSec: Long? = null, val database: String? = null)
