import AuloudCore
import SwiftUI
import UniformTypeIdentifiers

@main
struct AuloudApp: App {
    @StateObject private var playback = Playback()

    var body: some Scene {
        WindowGroup {
            Reader(playback: playback)
        }
    }
}

private struct Reader: View {
    @ObservedObject var playback: Playback
    @State private var picking = false

    var body: some View {
        NavigationStack {
            Group {
                if let book = playback.book, let chapter = playback.chapter {
                    VStack(spacing: 12) {
                        Menu {
                            ForEach(book.chapters, id: \.index) { entry in
                                Button("\(entry.index). \(entry.title)") {
                                    Task { await playback.select(entry.index) }
                                }
                            }
                        } label: {
                            Label(chapter.title, systemImage: "list.bullet")
                        }
                        .disabled(playback.loading)
                        .accessibilityHint("Choose a chapter")
                        if chapter.audio != nil {
                            transport
                            Divider()
                            let current = chapter.sentence(at: Int(playback.position * 1000))
                            ScrollView {
                                Text(current?.text ?? "No sentence timings for this chapter.")
                                    .font(.title2)
                                    .lineSpacing(6)
                                    .frame(maxWidth: 600, alignment: .leading)
                            }
                            .id(current?.sid)
                        } else {
                            Text("Text only").foregroundStyle(.secondary)
                            List(chapter.sentences, id: \.sid) { Text($0.text) }
                                .listStyle(.plain)
                        }
                    }
                    .padding()
                } else {
                    VStack(spacing: 18) {
                        Image(systemName: "book").font(.largeTitle)
                        Text("Choose the folder that contains manifest.json.")
                            .multilineTextAlignment(.center)
                        Button("Open book folder") { picking = true }
                            .buttonStyle(.borderedProminent)
                            .disabled(playback.loading)
                    }
                    .padding()
                }
            }
            .navigationTitle(playback.book?.title ?? "Auloud")
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    if playback.loading { ProgressView() }
                    if playback.book != nil {
                        Button("Open folder") { picking = true }.disabled(playback.loading)
                    }
                }
            }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { result in
            switch result {
            case .success(let url): Task { await playback.open(url) }
            case .failure(let error): playback.error = error.localizedDescription
            }
        }
        .alert("Auloud", isPresented: Binding(
            get: { playback.error != nil },
            set: { if !$0 { playback.error = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(playback.error ?? "")
        }
    }

    private var transport: some View {
        VStack(spacing: 12) {
            Text(Duration.seconds(playback.position).formatted(.time(pattern: .minuteSecond)))
                .monospacedDigit()
            HStack(spacing: 28) {
                Button { playback.seek(to: playback.position - 15) } label: {
                    Label("Back 15 seconds", systemImage: "gobackward.15")
                }
                Button { playback.toggle() } label: {
                    Label(playback.playing ? "Pause" : "Play",
                          systemImage: playback.playing ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 56))
                }
                Button { playback.seek(to: playback.position + 15) } label: {
                    Label("Forward 15 seconds", systemImage: "goforward.15")
                }
            }
            .labelStyle(.iconOnly)
            .font(.title)
        }
    }
}
