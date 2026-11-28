import Foundation
import os

/// Numbers only: never chat bodies, names or filenames. Read with
/// `log show --predicate 'subsystem == "app.nextroom"'` (see bench/run.sh).
enum Metrics {
    static let log = Logger(subsystem: "app.nextroom", category: "bench")

    /// Peak physical footprint of this process in MiB.
    static func peakMemoryMB() -> Double {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let result = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        return result == KERN_SUCCESS ? Double(info.ledger_phys_footprint_peak) / 1_048_576 : -1
    }

    static func mbps(_ bytes: Int64, _ seconds: Double) -> Double { seconds > 0 ? Double(bytes) / seconds / 1_000_000 : 0 }
}
