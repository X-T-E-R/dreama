import CoreMedia
import Darwin

/// The Mac clock every Dreama timestamp is expressed in: `CLOCK_UPTIME_RAW`, in nanoseconds.
///
/// `CLOCK_UPTIME_RAW` is `mach_absolute_time()` converted to nanoseconds, and the host-time clock
/// that ScreenCaptureKit stamps sample buffers with (`CMClockGetHostTimeClock()`) counts the same
/// mach ticks, so a capture PTS converts to this clock without any offset (see
/// `nanoseconds(fromHostTime:)`, checked by `HostClockTests`).
public enum HostClock {
    private static let timebase: mach_timebase_info_data_t = {
        var info = mach_timebase_info_data_t()
        mach_timebase_info(&info)
        return info
    }()

    /// Now, in `CLOCK_UPTIME_RAW` nanoseconds.
    @inline(__always)
    public static func nowNs() -> UInt64 {
        clock_gettime_nsec_np(CLOCK_UPTIME_RAW)
    }

    /// Converts mach absolute-time ticks to nanoseconds without overflowing for any uptime.
    public static func nanoseconds(fromMachTicks ticks: UInt64) -> UInt64 {
        let numer = UInt64(timebase.numer)
        let denom = UInt64(timebase.denom)
        if numer == denom { return ticks }
        let (hi, lo) = ticks.multipliedFullWidth(by: numer)
        return denom.dividingFullWidth((hi, lo)).quotient
    }

    /// Converts a host-time-clock `CMTime` (for example a ScreenCaptureKit sample buffer PTS) to
    /// `CLOCK_UPTIME_RAW` nanoseconds. Returns nil for invalid or non-numeric times.
    public static func nanoseconds(fromHostTime time: CMTime) -> UInt64? {
        guard time.isValid, time.isNumeric else { return nil }
        let ticks = CMClockConvertHostTimeToSystemUnits(time)
        return nanoseconds(fromMachTicks: ticks)
    }

    /// Milliseconds between two clock readings, for logs and stats (negative if `end < start`).
    public static func milliseconds(from start: UInt64, to end: UInt64) -> Double {
        (Double(end) - Double(start)) / 1_000_000
    }
}
