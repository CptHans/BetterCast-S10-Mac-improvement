# CM fork of BetterCast on upstream v24 — overall plan

Repo: this git repo, branch `cm/v24` (= upstream tag `v24`, 768de0c). Remotes: `origin` = upstream
StephenLovino/BetterCast, `gitea` = cm-gitea:hans/bettercast (private, working remote), `backup` = GitHub backup.

Target hardware: Mac (Apple silicon M4, macOS 27) as sender ⇄ Samsung Galaxy Tab S10 Ultra (SM-X926B,
One UI, Android 16+, S Pen: 4096 pressure levels, tilt X/Y ±63°, side button, BTN_TOOL_RUBBER) as receiver over USB (adb forward).

## Goal
1. Re-port the fork's own work, which was built on v18, onto v24 as fresh code (NOT a git merge):
   HEVC Main10 / Wide Color / HDR (BT.2020 PQ), 120 Hz wired tuning (AVE encoder, admission gate,
   0.1 s rate window), the stream-FPS control packet, Android HEVC SPS parsing + HDR display mode +
   decoder ranking + metrics. Upstream v24 already has: per-device codec, HEVC, Auto/30/60/120 frame rate,
   `.low_latency` decoder pick, decode-order output, audio, PiP. Reuse those; do not duplicate them.
2. Full S Pen support (pressure, tilt, hover, side button, eraser, palm rejection, full-rate samples).
3. Fix the Mac tablet event path so apps actually see pressure (v24 bug: `NSEvent.pressure` stays 1.0).

The wire contract between the two sides is `docs/cm/CONTRACT.md`. Follow it exactly.

## Reference material (read-only)
- `git show wip/v18-snapshot-hdr-120hz:<path>` — the newest version of the fork's v18 work (this is what
  is installed today). `git diff 88f883f wip/v18-snapshot-hdr-120hz -- <path>` shows exactly what the fork changed.
  Release notes of that work: `git show wip/v18-snapshot-hdr-120hz:docs/release-notes/v19.md`.
- Older variant: branch `pre-v19-hdr-120hz` (3 commits on tag v18). Prefer the wip branch when they differ.

## Parts (disjoint scopes)
- **Android lead (clage):** everything under `Sources/BetterCastReceiverAndroid/**`.
- **Mac part (Opus + workers, separate worktree):** `Sources/BetterCastSender/**`, `BetterCastSender-Info.plist`,
  `make_app.sh`, `Package.swift`. Includes disabling Sparkle auto-updates in our build.
- Nobody edits the other side's files, `docs/cm/CONTRACT.md` (Opus owns it) or other receivers (iOS, Windows, Linux).

## Constraints
- Builds run through `clage build-run` (Gradle goes to the remote build host). Never `--local` for Gradle.
- Builds run at background priority. Never install anything on the user's devices; Opus installs after review.
- Keep upstream code style: explanatory comments on non-obvious decisions, no dead code, no version strings in code.
- Commit in small logical commits with clear messages.
