import SwiftUI
import AppKit

struct HistoryView: View {
    @ObservedObject var ble: BLECentralManager
    @ObservedObject var history: HistoryStore
    @State private var confirmClear = false
    private var days: [Date] {
        Set(history.entries.map { Calendar.current.startOfDay(for: $0.date) }).sorted(by: >)
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("공유 기록").font(.title2)
                Spacer()
                Button("새로고침", action: history.refresh)
                Button("전체 삭제", role: .destructive) { confirmClear = true }
            }
            DisclosureGroup("기록 보관 설정") {
                Toggle("공유 기록 보관", isOn: Binding(get: { history.enabled }, set: history.setEnabled))
                Text("최근 7일 · 최대 100개 · 128 MiB. 실제 공유한 항목만 이 기기에 암호화해 저장합니다.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Text(history.status).font(.caption).foregroundStyle(.secondary)
            Text(ble.delivery).font(.caption).foregroundStyle(.secondary)
            if history.entries.isEmpty {
                Spacer()
                VStack(spacing: 12) {
                    Image(systemName: "clock.arrow.circlepath").font(.system(size: 36)).foregroundStyle(BridgeStyle.mint)
                    Text("함께 나눈 내용이 여기에 쌓여요.").font(.headline)
                    Text("공유한 텍스트와 이미지를 시간순으로 다시 찾을 수 있습니다.").foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        ForEach(days, id: \.self) { day in
                            Text(dayLabel(day)).font(.headline).padding(.top, 8)
                            ForEach(history.entries.filter { Calendar.current.isDate($0.date, inSameDayAs: day) }) { row in
                                BridgeCard {
                                    VStack(alignment: .leading, spacing: 8) {
                                        HStack {
                                            Text(row.date, style: .time).monospacedDigit()
                                            Text(row.direction == .toPhone ? "Mac → Galaxy" : "Galaxy → Mac")
                                            Spacer()
                                            Text(row.kind == .image ? "이미지 · \(row.bytes)바이트" : "텍스트 · \(row.bytes)바이트")
                                        }.font(.caption).foregroundStyle(.secondary)
                                        if let data = row.thumbnail, let image = NSImage(data: data) {
                                            Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: 192, maxHeight: 140)
                                                .accessibilityLabel("공유 이미지 미리보기")
                                        } else { Text(row.preview).lineLimit(3).textSelection(.enabled) }
                                        HStack {
                                            Button("복사") { ble.copyHistory(row.id) }
                                            Button("다시 보내기") { ble.resendHistory(row.id) }
                                                .disabled(ble.waiting || (row.kind == .image ? !ble.lanReady : !ble.canShare))
                                            Spacer()
                                            Button("삭제", role: .destructive) { history.delete(row.id) }
                                        }
                                    }.frame(maxWidth: .infinity, alignment: .leading)
                                }
                            }
                        }
                    }
                }
            }
        }.padding(24)
        .onAppear { history.start(); history.refresh() }
        .alert("이 Mac의 공유 기록을 모두 삭제할까요?", isPresented: $confirmClear) {
            Button("취소", role: .cancel) { }
            Button("전체 삭제", role: .destructive, action: history.clear)
        } message: { Text("이 기기의 기록만 삭제합니다. 상대 기기의 기록과 현재 클립보드는 유지됩니다.") }
    }
    private func dayLabel(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return "오늘" }
        if Calendar.current.isDateInYesterday(day) { return "어제" }
        return day.formatted(date: .abbreviated, time: .omitted)
    }
}
