# Daily behavior diary

The diary is disabled by default and keeps aggregate summaries in app-private
`SharedPreferences`. It reads Android `UsageStatsManager` data only after the
user grants Usage access. No notification content, screenshots, keyboard input,
location, or chat history is collected.

Android may delay `AlarmManager` delivery when the special exact-alarm access is
not granted, and OEM battery policies can delay or stop background delivery.
The diary uses `setExactAndAllowWhileIdle` when allowed and falls back to
`setAndAllowWhileIdle` if access is missing or revoked during registration.
Boot and app updates restore the diary independently of accessibility, reminders
and the nightly companion check. A separate receiver reschedules only the diary
on clock or time-zone changes.

The alarm's persisted `scheduledDate` is the local calendar day represented by
that alarm, while its `PendingIntent` intentionally carries no date extra. If the
alarm is delivered just after midnight, the receiver completes the scheduled day
once and records that date in the same-day processing guard. A delivery older than
one local day is treated as missed and is skipped, preserving the no-backfill
policy. Rescheduling writes the next trigger date and timestamp, which also
keeps duplicate or stale deliveries from running early.

With the diary enabled, the receiver saves a local summary even when the global
AI message switch (`WakePrefs.aiMessageEnabled`) is off. In that case it sends
no diary notification, queues no conversation notice and makes no AI request.
The day is processed. Turning the switch back on that day does not replay it.
The next scheduled day is eligible as usual.

With AI messages enabled, the diary queues a notice in the selected conversation,
falling back to the daily conversation if the selection is unavailable. Missing
Usage access and empty days produce an explicit status note by default. The
optional skip setting keeps those records local. A queued notice passes its
summary to the normal chat workflow, which may contact the configured model.

The persisted `last_sent_date` key tracks a processed or explicitly skipped
diary date. It does not confirm model generation, notification delivery or
that the user read a message. Clearing summaries preserves this guard.
