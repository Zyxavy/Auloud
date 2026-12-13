import AuloudCore
import AVFoundation
import Combine
import MediaPlayer

@MainActor
final class Playback: ObservableObject {
    @Published private(set) var book: ProbeBook?
    @Published private(set) var chapter: Chapter?
    @Published private(set) var loading = false
    @Published private(set) var playing = false
    @Published private(set) var position = 0.0
    @Published var error: String?

    private let player = AVPlayer()
    private let session = AVAudioSession.sharedInstance()
    private var folder: URL?
    private var timeObserver: Any?
    private var subscriptions = Set<AnyCancellable>()
    private var statusObserver: AnyCancellable?
    private var remoteTargets: [(MPRemoteCommand, Any)] = []
    private var resumeAfterInterruption = false
    private var reachedEnd = false

    init() {
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(value: 1, timescale: 5), queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                let seconds = self.player.currentTime().seconds
                if seconds.isFinite { self.position = max(0, seconds) }
            }
        }
        let notifications = NotificationCenter.default
        notifications.publisher(for: AVAudioSession.interruptionNotification, object: session)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] in self?.interrupted($0) }
            .store(in: &subscriptions)
        notifications.publisher(for: AVAudioSession.routeChangeNotification, object: session)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] note in
                let reason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
                if reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue {
                    self?.pause()
                }
            }
            .store(in: &subscriptions)
        notifications.publisher(for: .AVPlayerItemDidPlayToEndTime)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] note in
                guard let self, let item = note.object as? AVPlayerItem,
                      item === self.player.currentItem else { return }
                self.reachedEnd = true
                self.pause()
            }
            .store(in: &subscriptions)
        notifications.publisher(for: .AVPlayerItemFailedToPlayToEndTime)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] note in
                guard let self, let item = note.object as? AVPlayerItem,
                      item === self.player.currentItem else { return }
                self.pause()
                let failure = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                self.error = failure?.localizedDescription ?? "Check that the audio file is still available."
            }
            .store(in: &subscriptions)
        let commands = MPRemoteCommandCenter.shared()
        register(commands.playCommand) { $0.play() }
        register(commands.pauseCommand) { $0.pause() }
        register(commands.togglePlayPauseCommand) { $0.toggle() }
    }

    deinit {
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        for (command, target) in remoteTargets { command.removeTarget(target) }
        folder?.stopAccessingSecurityScopedResource()
    }

    private func register(_ command: MPRemoteCommand, action: @escaping @MainActor (Playback) -> Void) {
        command.isEnabled = false
        let target = command.addTarget { [weak self] _ in
            Task { @MainActor in
                if let self { action(self) }
            }
            return .success
        }
        remoteTargets.append((command, target))
    }

    func open(_ url: URL) async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        let scoped = url.startAccessingSecurityScopedResource()
        do {
            let (newBook, first) = try await Task.detached {
                let book = try ProbeBook(folder: url)
                return (book, try book.openChapter(1))
            }.value
            book = newBook
            load(first)
            folder?.stopAccessingSecurityScopedResource()
            folder = scoped ? url : nil
        } catch {
            if scoped { url.stopAccessingSecurityScopedResource() }
            self.error = error.localizedDescription
        }
    }

    func select(_ index: Int) async {
        guard let book, !loading else { return }
        loading = true
        defer { loading = false }
        do {
            let next = try await Task.detached { try book.openChapter(index) }.value
            load(next)
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func load(_ next: Chapter) {
        pause()
        statusObserver = nil
        player.replaceCurrentItem(with: nil)
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        chapter = next
        position = 0
        reachedEnd = false
        for (command, _) in remoteTargets { command.isEnabled = next.audio != nil }
        guard let url = next.audio else { return }
        let item = AVPlayerItem(url: url)
        player.replaceCurrentItem(with: item)
        statusObserver = item.publisher(for: \.status)
            .receive(on: DispatchQueue.main)
            .sink { [weak self, weak item] status in
                guard let self, let item, item === self.player.currentItem, status == .failed else { return }
                self.pause()
                self.error = item.error?.localizedDescription ?? "Cannot play this chapter."
            }
    }

    func toggle() {
        if playing { pause() } else { play() }
    }

    private func play() {
        guard let item = player.currentItem else { return }
        guard item.status != .failed else {
            error = "Reopen the folder to retry this chapter."
            return
        }
        do {
            try session.setCategory(.playback, mode: .spokenAudio)
            try session.setActive(true)
            if reachedEnd { seek(to: 0) }
            player.play()
            playing = true
            updateNowPlaying()
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func pause() {
        resumeAfterInterruption = false
        player.pause()
        playing = false
        updateNowPlaying()
    }

    func seek(to seconds: Double) {
        guard let duration = chapter?.durationMs else { return }
        reachedEnd = false
        position = min(max(seconds, 0), Double(duration) / 1000)
        let time = CMTime(seconds: position, preferredTimescale: 1000)
        player.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
        updateNowPlaying()
    }

    private func interrupted(_ note: Notification) {
        guard let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt else { return }
        if type == AVAudioSession.InterruptionType.began.rawValue {
            let wasPlaying = playing
            pause()
            resumeAfterInterruption = wasPlaying
        } else {
            let flags = note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let resume = AVAudioSession.InterruptionOptions(rawValue: flags).contains(.shouldResume)
            if resumeAfterInterruption && resume { play() }
            resumeAfterInterruption = false
        }
    }

    private func updateNowPlaying() {
        guard let book, let chapter, let duration = chapter.durationMs else { return }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: chapter.title,
            MPMediaItemPropertyAlbumTitle: book.title,
            MPMediaItemPropertyPlaybackDuration: Double(duration) / 1000,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: position,
            MPNowPlayingInfoPropertyPlaybackRate: playing ? 1.0 : 0.0
        ]
    }
}
