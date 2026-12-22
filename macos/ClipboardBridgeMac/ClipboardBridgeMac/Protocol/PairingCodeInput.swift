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
        if let invalidPosition { return "\(invalidPosition)번째 글자를 확인해 주세요. 숫자와 영문 A–F만 쓸 수 있어요." }
        if count == 0 { return "Galaxy에 표시된 코드를 입력해 주세요. 띄어쓰기와 하이픈은 있어도 돼요." }
        if count < 32 { return "\(32 - count)자를 더 입력해 주세요." }
        if count > 32 { return "\(count - 32)자가 더 들어갔어요. 32자리인지 확인해 주세요." }
        return "다 입력했어요. 저장하면 Galaxy와 연결을 시작해요."
    }
}
