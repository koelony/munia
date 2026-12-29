# Live text from Koelony Cloud

How a hold on Koelony Cloud shows text while the finger is down without being counted more than once.
Part of [hold to talk](index.md).

## Offer and fallback

The service says in its capabilities reply that it takes live audio: `"live": ["socket"]`. Without that, because the service is
older, the feature is off, or no computer behind the service can do it, a hold works like any other recording: a chunk
ends at a pause after 20 s or at 28 s, goes out once, and the text is there on release.

## One hold

```
finger down  ──► open two connections, no audio and no words
300 ms       ──► microphone, then a WebSocket for this hold
speaking     ──► 200, later 400 ms of audio  ◄── draft, draft, draft
pause, 28 s  ──► "cut"                       ◄── final text of that chunk, which is settled
silence      ──► nothing, "ping" every 8 s
release      ──► "cut", "end"                ◄── final text, then "done"
                 one polish request          ◄── polished text
```

- **Audio is 16 kHz, 16-bit, mono, uncompressed.** That is 32 KB a second, once. Repeating the open chunk
  every half second would send ten times as much for a ten-second hold.
- **Speech before the connection is ready isn't lost.** Up to ten seconds wait in memory and go first.
- **The drafts are paced by the service.** They use the same rules as quick text on a paired device: at
  most one at a time, at most half of the time of the model, and none without new voice. Slow drafts only
  come less often. They don't end a chunk early, because the audio is sent once however long the chunk is.
- **The final is counted, drafts are not.** The service counts the words of each finished chunk once,
  even if the same chunk also arrives as an ordinary request.
- **Settling costs no extra request.** A "cut" is a message on the same connection. The last draft usually
  covers the whole part, and the service then uses it as the final without running the model again.
- **Moving the finger away sends "cancel".** Nothing is counted. By then the service has heard the speech
  so far, which differs from a tap or a paired device, where nothing leaves before the end. Speech without
  a final uses a small allowance for each account. When that is used up, holds work without live text for a while.

## When it goes wrong

No text is lost, and nobody is told: the person keeps talking, and the words come on release. The log has the reason.

Every finished chunk also has its file, as in any dictation. If the connection is refused, drops, reports
an error or doesn't answer in time, the file goes out as an ordinary request under the same name, so it is
counted once whichever answer arrives. From then on no part settles at a pause, because each one would be a request
of its own that counts. What settled before stays. Munia waits 1.5 s for a connection that never opened, and 4 s plus a
tenth of the audio for one that did. There is no second connection within a hold, because it would have to
send the open chunk again.

Signing out or changing the host closes the connection. A final that arrives afterwards isn't used.

## Measurements

Middle values in milliseconds, 2026-12-27, on a development service. The app ran in an emulator with 8.5 s of speech
and 70 ms added to everything it sent, much like mobile data. Six holds, against four without live text:

| | Without live text | With live text |
| --- | --- | --- |
| Finger down to first text | 12,134 | 1,715 |
| Between updates | – | 500 |
| Release to raw text | 3,193 | 803 |
| Release to polished text | 4,432 | 1,815 |

- **The audio is already there on release**, so a slow network costs little.
- **Speech recognition alone is fast enough to show at once.** Polish adds about a second, so the raw text comes first.
