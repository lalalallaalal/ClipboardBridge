import Foundation

/// Sizes and times as people read them. The Galaxy app has the same two functions, so both screens agree.
func sizeText(_ bytes: Int) -> String {
    if bytes < 1024 { return "\(bytes)바이트" }
    let kilobytes = Int((Double(bytes) / 1024).rounded())
    if kilobytes < 1024 { return "\(kilobytes)KB" }
    let megabytes = String(format: "%.1f", Double(bytes) / 1_048_576)
    return Double(megabytes)! < 1024 ? "\(megabytes)MB" : String(format: "%.1fGB", Double(bytes) / 1_073_741_824)
}

func durationText(_ seconds: TimeInterval) -> String {
    seconds < 0.1 ? "0.1초 미만" : String(format: "%.1f초", seconds)
}
