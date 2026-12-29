# Picture for a head-up display

The car app can hand the phone's Android Auto picture to one other app, so that it can be shown on
a head-up display whatever is on the main screen. The other app must be signed with the same key.

## How it works

While a consumer is attached, every complete video access unit from the phone is decoded a second
time, by a decoder of its own, straight into the consumer's `Surface`. This does not depend on the
projection window. When that window is covered, the phone is no longer told to stop the picture,
so the stream keeps coming.

The consumer gets the whole Android Auto frame. Cropping and colour changes are its own business
(a `TextureView` with a transform, or a GL shader).

## Protocol

Bind to the service:

- package `com.arrradu.aa900`
- action `com.arrradu.aa900.HUD_VIDEO`
- the consumer's manifest needs `<uses-permission android:name="com.arrradu.aa900.permission.HUD_VIDEO" />`
  and, on Android 11 and later, a `<queries>` entry for the package

The binder is a `Messenger`.

| Direction | `what` | Content |
|---|---|---|
| to service | 1 attach | `data`: `surface` (a `Surface`); `replyTo`: the consumer's `Messenger` |
| to service | 2 detach | nothing |
| to consumer | 100 state | `arg1` width, `arg2` height; `data`: `protocol` (1), `supported`, `connected`, `rendering`, `width`, `height`, `mime` |

A second attach replaces the first surface. Unbinding, or the consumer's process dying, detaches.
Width and height are 0 until the first picture is decoded. `rendering` turns true with the first
frame drawn after each (re)start.

## What to expect

- After attaching in the middle of a session there is no picture until the phone sends a keyframe.
  The car app asks for one by giving video focus up and taking it back, which shows on the main
  screen as a short blink.
- The surface is drawn at the stream's size and frame rate; a `TextureView` scales it.
- Needs Android 6 or later.
