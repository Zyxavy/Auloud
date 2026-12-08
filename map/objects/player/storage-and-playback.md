---
type: object
cluster: player
universe: live
status: verified
verified: 2026-12-08 at dd116c5
entity: ../../../player/app/src/main/java/app/auloud/player/storage/BundleStorage.kt
---

# Player storage and playback

`BundleStorage` gives Player access to bundle files through storage implementations. `PlaybackService` owns book playback and the active chapter.

## Why this shape

The same playback code can read bundles on different storage backends. Chapter-scoped reads and streamed audio keep memory bounded on the supported tablets.

## Shape

See the [storage interface](../../../player/app/src/main/java/app/auloud/player/storage/BundleStorage.kt#L19), [Room library import](../../../player/app/src/main/java/app/auloud/player/data/RoomLibraryRepository.kt#L46), and [playback service](../../../player/app/src/main/java/app/auloud/player/playback/PlaybackService.kt#L96).

## Connected to

The library imports the [book bundle](../bundle-and-fixtures/book-bundle.md). The [chapter loader](../../../player/app/src/main/java/app/auloud/player/bundle/ChapterTextLoader.kt) validates active chapter text for playback and the [Reader](../../../player/app/src/main/java/app/auloud/player/reader/ReaderScreen.kt). The original PDF and EPUB views also read retained source files through storage. Bookmarks and highlights persist in [Room](../../../player/app/src/main/java/app/auloud/player/data/ReaderMark.kt).

Voice favorites live in [Player voice preferences](../../../player/app/src/main/java/app/auloud/player/tts/PrefsTtsStore.kt). Settings and book voice menus share them.

## If you change this

For a storage change, check filesystem, SAF, and routing implementations. For a chapter change, check rendered and live paths and the read-along consumer.

## Surfaces

Player import, library, rendering, reader, and playback code use the storage or chapter interfaces.

## See

[Storage](../../../player/app/src/main/java/app/auloud/player/storage/) · [Playback service](../../../player/app/src/main/java/app/auloud/player/playback/PlaybackService.kt)
