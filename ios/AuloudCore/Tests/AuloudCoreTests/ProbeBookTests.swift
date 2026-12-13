import Foundation
import XCTest
import AuloudCore

final class ProbeBookTests: XCTestCase {
    private func fixture(_ name: String) -> URL {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { url.deleteLastPathComponent() }
        return url.appendingPathComponent("spec/fixtures/\(name)")
    }

    func testScribePauseKeepsPreviousSentence() throws {
        let book = try ProbeBook(folder: fixture("scribe-golden"))
        let chapter = try book.openChapter(1)
        XCTAssertEqual(chapter.audio?.pathExtension, "mp3")
        XCTAssertEqual(chapter.sentence(at: 899)?.text, "Chapter One")
        XCTAssertEqual(chapter.sentence(at: 900)?.sid, 2)
    }

    func testPartialBookSwitchesToTextOnly() throws {
        let book = try ProbeBook(folder: fixture("partial-aac-golden"))
        let audio = try book.openChapter(1)
        XCTAssertEqual(audio.audio?.pathExtension, "m4a")
        XCTAssertEqual(audio.sentence(at: 1000)?.sid, 2)
        let text = try book.openChapter(2)
        XCTAssertNil(text.audio)
        XCTAssertNil(text.sentence(at: 0))
        XCTAssertFalse(text.sentences.isEmpty)
        XCTAssertThrowsError(try book.openChapter(0))
    }

    func testRejectsInconsistentRenderState() {
        XCTAssertThrowsError(try ProbeBook(folder: fixture("bad-2.0-complete"))) {
            XCTAssertEqual($0 as? BookError, .invalid("manifest.json"))
        }
    }
}
