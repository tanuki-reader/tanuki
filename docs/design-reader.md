# Reader — design

How the reader is put together, and why. The code's KDoc covers each piece. This page covers the whole and the rules between the pieces.

## The shape

The reader reads **across chapters without reloading**. It keeps a sliding window of at most three chapters (previous · current · next). Their pages are flattened into one item list, with a transition slide at each chapter boundary. Crossing into the next chapter is therefore just one more page: there is no navigation and no new ViewModel.

```
ObserveManga ┐                      ┌─ ReaderWindow (pure value) ─ items(session) ─┐
ObserveChapters ┴► Spine ─sameAs─► ReaderSession     (current id, pages, loading)            │
                 (pure)  siblings()  (pure)                                                    ▼
GetReaderPages ──► ReaderViewModel.loadChapter ──► window ──► frames ──► buildContent ──► uiState
                                                                       (pure)        └─► commands (Jump)
ConnectionObserver ──► PagePrefetchBudget ──pagesAround()──► Compose PagePrefetch / SwiftUI prefetch
```

Everything under `features/reader/logic/.../viewmodel/`:

| Piece | Kind | Owns |
|---|---|---|
| `Spine`, `ReaderSession` (`ReaderSession.kt`) | pure | Which chapters the reader pages through: hidden groups filtered out (the opened chapter always kept), sorted, one per number. `sameAs` ignores reading progress. |
| `ReaderWindow` | pure value | Which chapter is being read, whose pages are held, which fetches are in flight. `items(session)` flattens it. |
| `buildContent` (`ReaderContentBuilder.kt`) | pure | `ReaderState.Content`, built from the session, the window's items, the page, `Chrome` and `Extras`. |
| `PagePrefetchBudget` | pure | How many pages to warm (from the connection), and which ones (`pagesAround`). |
| `ReaderViewModel` | wiring | Inputs, the per-session pipelines, fetching, jumps, progress, action handlers. |

## Pipelines

`bootstrap` (`Resolving` / `Failed` / `Ready(session)`) is the gate; each stage *is* one `ReaderState`. Once a session is ready, `runSession` runs three loops, and they are cancelled together when the session is replaced by a retry or a re-projected spine:

- **content:** `frames × page × chrome × extras → buildContent → uiState`. It then completes any pending jump, so the jump's key is valid against the list just published.
- **fetch:** every change of current chapter warms that chapter and the next one.
- **settle:** once the chapter has been quiet for `EVICT_QUIET_MS` and the viewport is still, evict whatever is outside the window and warm the previous chapter.

Outside the session there are three more loops:
- the debounced progress writer
- the live spine (`reproject`)
- the chrome auto-hide

## Rules

- **The window names its chapter by id, not position.** The spine is live: a library update can insert or drop a chapter mid-read.
- **The chapter being read is never evicted.** A cache smaller than the window would empty the screen mid-read, which is why the current chapter and the cache are one value.
- **Moving and evicting are separate.** Focus moves mid-gesture, and dropping items above a moving viewport shoves what is on screen. Eviction therefore waits for a quiet chapter and a still viewport. The full reasoning lives in `ReaderWindow`'s KDoc.
- **Held chapters stay contiguous.** That is what lets `items()` walk outward from the current chapter.
- **A fetch from outside the window is dropped** (`withPages`). Otherwise the window would grow every time the user out-ran a load.
- **A spine change that removes the chapter being read is ignored** until the reader leaves it.
- **Jumps:** a held chapter is jumped to at once. Any other chapter is fetched, and the jump lands with its pages; for a far chapter, that means the window is reseated onto it in one write. The jump is dropped if the fetch fails or the reader moves to another chapter first. The landing logic sits in `loadChapter`, so it holds whichever caller started the fetch.

## Viewport anchoring is the layout's job

When the list is re-indexed above the viewport (the previous chapter prepended, or the chapter two behind evicted), the platform keeps the page on screen. The ViewModel sends no command for it.

- **Compose:** both layouts are keyed by `ReaderItem.key`. `PinOnReindex` covers shifts larger than Compose's key lookup reaches (about 100 items).
- **SwiftUI:** `ReaderScreen.reanchor()` runs when `items.first?.key` changes, or when scrolling stops if the change came mid-scroll. It scrolls only if the focused page has left the screen, and any jump cancels it.

This matches Mihon (adapters keep the position by item identity) and Suwatte (an offset-preserving layout).

## Why `TanukiViewModel` and not `StateViewModel`

`asState` doesn't fit, for three reasons:
1. Its hop to `default` would race `focusedItemKey`/`pendingJump`, which the main thread also writes.
2. A jump must be sent after the list it names is published, which nothing upstream of `stateIn` can do.
3. `WhileSubscribed` would reseed `frames`' memoizing `scan` on a screen that never leaves the foreground.

## Known gaps

- **Progress lost on close:** a progress write still inside the 400 ms debounce is lost when the reader closes, because the debounce rides on `viewModelScope`. Mihon's fix is an app-scoped writer behind a mutex.
- **Wasted manga query:** the spine's manga query re-runs on each of the reader's own progress writes, only to be discarded by `sameAs`. A narrow "reading mode + scanlator filter" query would fix it.
