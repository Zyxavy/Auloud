import Foundation

public enum BookError: LocalizedError, Equatable {
    case version(String, String)
    case invalid(String)
    case inaccessible(String)

    public var errorDescription: String? {
        switch self {
        case let .version(path, version):
            return "\(path): unsupported spec_version \"\(version)\". Use 1.0, 1.1, 1.2 or 2.0."
        case let .invalid(path):
            return "Check the contents of \(path) and open the book again."
        case let .inaccessible(path):
            return "Cannot open \(path). Download the complete folder in Files and try again."
        }
    }
}

public struct ProbeBook: Sendable {
    private struct Header: Decodable {
        let specVersion: String
    }

    public struct Entry: Decodable, Sendable {
        public let index: Int
        public let title: String
        fileprivate let audio: String?
        fileprivate let durationMs: Int?
        fileprivate let text: String
    }

    private struct Manifest: Decodable {
        let title: String
        let chapters: [Entry]
        let renderState: String?
    }

    private let root: URL
    private let version: String
    public let title: String
    public let chapters: [Entry]

    public init(folder: URL) throws {
        let path = "manifest.json"
        let root = folder.resolvingSymlinksInPath().standardizedFileURL
        let (version, book): (String, Manifest) = try Self.read(root, path)
        guard !book.chapters.isEmpty else { throw BookError.invalid(path) }
        for (offset, entry) in book.chapters.enumerated() {
            guard entry.index == offset + 1, entry.text.hasSuffix(".json") else {
                throw BookError.invalid(path)
            }
            if let audio = entry.audio {
                guard let duration = entry.durationMs, duration > 0,
                      audio.hasSuffix(".mp3") || (version == "2.0" && audio.hasSuffix(".m4a"))
                else { throw BookError.invalid(path) }
            } else if version != "2.0" || entry.durationMs != nil {
                throw BookError.invalid(path)
            }
        }
        let count = book.chapters.filter { $0.audio != nil }.count
        let state = count == 0 ? "none" : count == book.chapters.count ? "complete" : "partial"
        guard book.renderState == (version == "2.0" ? state : nil) else {
            throw BookError.invalid(path)
        }
        self.root = root
        self.version = version
        title = book.title
        chapters = book.chapters
    }

    public func openChapter(_ index: Int) throws -> Chapter {
        guard index > 0, index <= chapters.count else { throw BookError.invalid("manifest.json") }
        let entry = chapters[index - 1]
        let (chapterVersion, body): (String, Body) = try Self.read(root, entry.text)
        guard chapterVersion == version, body.chapter == index, body.durationMs == entry.durationMs
        else { throw BookError.invalid(entry.text) }
        let sentences = body.blocks?.flatMap { $0.sentences ?? [] } ?? []
        var previousEnd = 0
        for (offset, sentence) in sentences.enumerated() {
            guard sentence.sid == offset + 1 else { throw BookError.invalid(entry.text) }
            switch (entry.durationMs, sentence.startMs, sentence.endMs) {
            case let (.some(duration), .some(start), .some(end)):
                guard previousEnd <= start, start < end, end <= duration, offset > 0 || start == 0
                else { throw BookError.invalid(entry.text) }
                previousEnd = end
            case (nil, nil, nil): break
            default: throw BookError.invalid(entry.text)
            }
        }
        let audio = try entry.audio.map { try Self.file(root, $0) }
        return Chapter(title: entry.title, audio: audio, durationMs: entry.durationMs, sentences: sentences)
    }

    private static func read<T: Decodable>(_ root: URL, _ path: String) throws -> (String, T) {
        let url = try file(root, path)
        guard let data = try? Data(contentsOf: url) else { throw BookError.inaccessible(path) }
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        guard let header = try? decoder.decode(Header.self, from: data) else { throw BookError.invalid(path) }
        guard ["1.0", "1.1", "1.2", "2.0"].contains(header.specVersion) else {
            throw BookError.version(path, header.specVersion)
        }
        guard let result = try? decoder.decode(T.self, from: data) else { throw BookError.invalid(path) }
        return (header.specVersion, result)
    }

    private static func file(_ root: URL, _ path: String) throws -> URL {
        let parts = path.split(separator: "/", omittingEmptySubsequences: false)
        guard root.isFileURL, !path.contains("\\"), !path.contains(":"), !path.contains("\0"),
              parts.allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." })
        else { throw BookError.invalid(path) }
        let url = root.appendingPathComponent(path).resolvingSymlinksInPath().standardizedFileURL
        guard url.pathComponents.starts(with: root.pathComponents),
              (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true
        else { throw BookError.inaccessible(path) }
        return url
    }

    private struct Body: Decodable {
        let chapter: Int
        let durationMs: Int?
        let blocks: [Block]?
    }

    private struct Block: Decodable {
        let sentences: [Sentence]?
    }
}

public struct Sentence: Decodable, Sendable {
    public let sid: Int
    public let text: String
    public let startMs: Int?
    fileprivate let endMs: Int?
}

public struct Chapter: Sendable {
    public let title: String
    public let audio: URL?
    public let durationMs: Int?
    public let sentences: [Sentence]

    public func sentence(at milliseconds: Int) -> Sentence? {
        guard audio != nil else { return nil }
        var low = 0
        var high = sentences.count
        while low < high {
            let middle = low + (high - low) / 2
            if let start = sentences[middle].startMs, start <= milliseconds {
                low = middle + 1
            } else {
                high = middle
            }
        }
        return low == 0 ? nil : sentences[low - 1]
    }
}
