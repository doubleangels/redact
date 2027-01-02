# Quality of Life roadmap

Forty small improvements found by reading the code after 1.15.0. Each is its own commit, with tests.

| | |
|---|---|
| **Status** | Built, still to be tried on a device |
| **Size** | Large in total, small each |
| **Depends on** | Nothing |

## Rules for every item

- No clean check is weakened and no fail-closed path starts passing files.
- Nothing about a file is added to Sentry. New breadcrumbs say what happened, never to which file.
- New text goes into `values/` and all 12 locales in the same commit.
- No new permission and no new exported component.
- Each item is done when its tests pass. The whole set is done when the full unit tests, the 90% coverage gate, lint, the translation checker and the release manifest check pass.

## Order

Item 21 goes first because it can make files fail. Then 1 to 40 in number order, with 23 built together with 5 because both change how Censor saves.

## Clean and Convert

**1. Show Convert's result line.** `statusText` is `gone` and no code shows it. Show it after a finished or cancelled convert, hide it otherwise, as Clean does. Test the visibility per state.

**2. Say when another job is running.** The message goes to a progress line that is hidden when idle. `ProcessingRepository` gets a one-time "refused" event that the tab shows as a notice. The progress message stays, as other code reads it. Test that each refusal raises one event and a rotation doesn't repeat it.

**3. Say what was saved after Cancel.** Clean and Convert replace CANCELLED with IDLE at once. Keep CANCELLED until the selection changes or a new job starts, show "Cancelled. N files were saved." and offer Share, Scan, Open. The cancelled run reports its final count once its last file stops, unless a newer run has started.

**4. Fix the Censor message that names a missing setting.** `censor_saved_downscaled` sends people to Max Processing Resolution, which Settings no longer has. Say the photo was too large to save at full size on this phone.

**5. Cancel for Censor video saves.** Save Copy turns into Cancel while a video saves. Each save gets its own transcode owner and cancel flag, passed to `VideoCensorExporter`, which already stops between steps and deletes its working copy. A cancel isn't counted or reported as a failure. Photo saves stay without Cancel, as they take moments.

**6. Add files to a selection.** With files selected, Select in Clean and Convert adds what was picked, without duplicates, up to the 100 limit. Drop and paste add too. Clear still empties it. Scan's Clean This File and shares into Convert still replace, as they mean "this file".

**7. Remove one file in Clean.** A small close button on each thumbnail, as Convert's rows have. Hidden while a clean runs.

**8. Failed Files and Retry in Convert.** Record each failed file and its reason in the repository and reuse `FailedFiles`, with Convert's wording for the reason.

**9. Batch Scan cleans only what needs it.** With some files already clean, the button becomes "Clean N Files" and passes only files that carry something or couldn't be read.

**10. Open a file from the batch summary.** The summary lists every file with what it carries. Tapping one scans it.

**11. Accept the first 50 of a larger share.** Redact refuses 51 files outright today. Take the first 50 and say so, as Convert's share does. Share Without Saving keeps refusing, because silently sharing part of a selection is wrong there.

**12. Open Folder after a batch.** Shown when several files were saved, where Open shows for one. Reuses the lookup behind the folder buttons in Settings.

**13. Notifications open their own tab.** Each job's notification carries its tab, with its own request code so they don't overwrite each other. Censor gets its own title and ID instead of Clean's.

**14. Cancel and Share on notifications.** Cancel goes to a non-exported receiver. Share opens the share sheet for the saved copies. Both need the phone unlocked.

**15. Real progress when sharing into Redact.** The dialog's bar never fills. Show the copy step, then the percentage across all files.

**16. Censor video saves continue in the background.** The export moves to an executor that lives with the app, holds the foreground service and posts a result notification. Cache sweeps count it as a running job so its working file is safe.

**17. Separate photo and video formats.** A mixed batch gets one row of chips for photos and one for videos, in place of pairs like "JPEG / H.264".

**18. Image quality on the Convert tab.** High, Balanced and Smaller File under the photo formats. It writes the existing setting, like Clean's chips do. Hidden for PNG, which has no quality.

**19. Search in Settings.** A search field that hides the cards and rows that don't match by title or description.

**20. Several photos in Censor.** Picking several opens the first and queues the rest. The card shows "2 of 5" and a Next button. Next asks before dropping unsaved edits. Each file is still censored and saved on its own.

## Bugs found in the second pass

**21. Lock the selection while a job runs.** Drop, paste, Scan's Clean This File and shares into Convert can replace the list mid-job and release read access to files still waiting. The repository refuses the change while that tab's job runs, and the tab says why. A pick that finishes loading after a job started is refused too.

**22. Count censored videos as videos.** `CensorViewModel.save()` passes `false` for the video flag. Pass the real one.

**23. Opening a file doesn't wait for a video save.** Comes with 5 and 16, as the export leaves the shared thread.

## Clean and share

**24. Name everything that was removed.** Add date, camera or phone, and names to the summary, with file counts for a batch. The numbers already exist in `CleanSummary`.

**25. Say what was removed when sharing into Redact.** The same summary as a toast while the share sheet opens.

**26. Ask before copying shared files.** Move the confirmation ahead of the copy and give the number of files.

**27. Delete Originals after a clean.** A button beside the result while the setting is off. It uses the same request, so Android still asks. Only sources that were cleaned and saved are offered.

**28. Tap a Clean thumbnail to scan it.** Opens the file in Scan. The selection stays.

**29. Undo after Clear.** A notice with Undo in Clean and Convert. Read access is released when the notice goes, not at Clear, or the files couldn't be read after Undo.

**30. Show reduced precision on the chips.** Keep Location shows Approximate Location and Keep Date shows Date Only while those options are on.

## Scan and Convert

**31. Close button in Scan.** Clears the file, its rows and the saved state, and returns to the empty screen.

**32. Collapsible Scan sections.** Tapping a section title hides its rows. A search shows matches in every section. Announced as expanded or collapsed.

**33. Mark what Clean keeps.** Rows a clean would keep with the current settings get a Kept label. The label comes from the same rules the cleaner uses, never a second list. A row Redact can't vouch for gets no label, since a wrong "removed" would mislead.

**34. Share several files to Scan.** The existing Scan share target also takes several files and opens the batch summary. Same inbound URI checks as the other targets.

**35. File sizes in Convert.** Each row shows its size, and "4.2 MB → 1.1 MB" after converting. Read off the main thread.

## Censor and navigation

**36. Duplicate an area.** A button beside Delete copies the selected rectangle with its effect, times and keyframes, slightly offset. One undo step.

**37. Previous and next frame.** Two buttons by the time slider, one frame each.

**38. Recover Censor edits.** The areas, crop and file go into Android's saved instance state, which Android drops when the screen is closed for good. Redact writes nothing to storage, so there is nothing to delete. Very large brush drawings are left out, as saved state has a size limit.

**39. Back returns to Clean.** Back on another tab goes to Clean first. Censor's full screen and unsaved edits questions still come before it.

**40. Add Quick Settings tiles from Settings.** One row per tile, Android 13 and later, using Android's own request dialog.

## Where the build differs from the plan

- **14:** Cancel in the notification goes through the service that already runs the job, not a new receiver. Files being shared into Redact have no Cancel there, as the share screen has its own.
- **6:** picking after a finished job starts a new selection instead of adding to the finished one.
- **33:** there are two labels. Partly Kept marks what is rounded, such as an approximate location, since Kept alone would say too much.
- **38:** edits too large to keep are left out whole, never in part. A photo that came back with some areas missing could be saved uncovered.
- **Also fixed:** the question before sharing a scan report had a button that said Open Maps.

## Risks

| Risk | What guards against it |
|---|---|
| 16 changes who owns an export | The export and its checks stay the same. Only the thread, the service and the cancel path change |
| 29 delays releasing read access | Access is for files the person picked, and the release still happens |
| 33 could claim something false | Uses the cleaner's own rules and stays silent when unsure |
| 27 deletes originals | Android's own trash confirmation, and only for files with a saved clean copy |

## Needs a device

The unit tests can't show real video codecs, the share sheet or how a full screen looks. Before release, `/test` and `/verifyclean` should cover 5, 14, 16, 17, 27, 38 and 40 in particular.
