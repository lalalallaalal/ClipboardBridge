import Foundation

/// File names from the phone. The Galaxy app has the same rules; they are applied again to whatever arrives here.
nonisolated enum FileNames {
    static let maxBytes = 200
    private static let fallback = "파일"
    /// Invisible marks that change the reading direction can make "exe.pdf" out of "fdp.exe".
    private static func hidden(_ c: Unicode.Scalar) -> Bool {
        c.value < 0x20 || (0x7F...0x9F).contains(c.value) || (0x200E...0x200F).contains(c.value)
            || (0x202A...0x202E).contains(c.value) || (0x2066...0x2069).contains(c.value) || c.value == 0xFEFF
    }
    static func clean(_ raw: String) -> String {
        var name = String(String.UnicodeScalarView(raw.precomposedStringWithCanonicalMapping.unicodeScalars.filter { !hidden($0) }))
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_").trimmingCharacters(in: .whitespacesAndNewlines)
        if name.hasPrefix(".") { name = "_" + name.drop { $0 == "." } }
        while name.hasSuffix(".") || name.hasSuffix(" ") { name.removeLast() }
        if name.isEmpty || name == "_" { return fallback }
        guard name.utf8.count > maxBytes else { return name }
        var ending = ""
        if let dot = name.lastIndex(of: "."), dot > name.startIndex, name[dot...].utf8.count <= 20 { ending = String(name[dot...]) }
        let room = maxBytes - ending.utf8.count
        var base = String.UnicodeScalarView(), used = 0
        for scalar in name.dropLast(ending.count).unicodeScalars {
            let size = String(scalar).utf8.count
            if used + size > room { break }
            base.append(scalar); used += size
        }
        return String(base).trimmingCharacters(in: .whitespaces) + ending
    }
}
