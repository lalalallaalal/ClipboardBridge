import Foundation

/// Input feedback shares the exact separators and alphabet of the protocol parser.
struct PairingCodeInput {
    let count: Int
    let invalidPosition: Int?
    var isValid: Bool { count == 32 && invalidPosition == nil }
    init(_ input: String) {
        let characters = Array(input.filter { !$0.isWhitespace && $0 != "-" })
        count = characters.count
        invalidPosition = characters.firstIndex(where: { !$0.isASCII || !$0.isHexDigit }).map { $0 + 1 }
    }
    var message: String {
        if let invalidPosition { return "공백·하이픈을 제외한 \(invalidPosition)번째 문자를 확인하세요. 숫자 0–9와 영문 A–F만 사용할 수 있습니다." }
        if count == 0 { return "S23에서 표시한 코드를 입력하세요. 공백과 하이픈은 있어도 됩니다." }
        if count < 32 { return "\(32 - count)자 더 입력하면 됩니다." }
        if count > 32 { return "\(count - 32)자가 많습니다. 32자리인지 확인하세요." }
        return "입력 형식이 맞습니다. 저장 후 상대 기기와 인증합니다."
    }
}
