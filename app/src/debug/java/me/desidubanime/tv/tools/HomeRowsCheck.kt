package me.desidubanime.tv.tools

import me.desidubanime.tv.util.HomeRows

/**
 * Standalone check for [HomeRows] — the rule that keeps the New Episodes row
 * and the New Releases row from being the same list. DEBUG SOURCE SET on
 * purpose: it never ships in a release APK and needs no test dependency.
 *
 *   gradlew.bat --init-script tools/search_check/check.init.gradle :app:homeRowsCheck
 *
 * Exits non-zero when a check fails.
 */

private var checks = 0
private var failures = 0

private fun expect(name: String, actual: Any?, expected: Any?) {
    checks++
    val ok = actual == expected
    if (!ok) failures++
    println((if (ok) "  ok    " else "  FAIL  ") + name + if (ok) "" else "  -> got $actual, expected $expected")
}

fun main() {
    println("== stamp parser ==")
    expect("epoch", HomeRows.stampMinutes("1970-01-01T00:00:00"), 0L)
    expect(
        "one day apart is 1440 minutes",
        HomeRows.stampMinutes("2026-12-09T17:53:00")?.minus(HomeRows.stampMinutes("2026-12-08T17:53:00") ?: 0L),
        1_440L,
    )
    expect("zone suffix ignored", HomeRows.stampMinutes("2026-12-09T17:53:06+05:30"), HomeRows.stampMinutes("2026-12-09T17:53:06"))
    expect("garbage", HomeRows.stampMinutes("not a date"), null)
    expect("too short", HomeRows.stampMinutes("2026-12"), null)
    expect("bad month", HomeRows.stampMinutes("2026-13-09T17:53:06"), null)

    println("== new episode or new release ==")
    // A post created and edited seconds later is ONE upload: a release.
    expect(
        "brand-new post (11s apart) is a release",
        HomeRows.gotNewEpisode("2026-12-09T17:53:06", "2026-12-09T17:53:17"),
        false,
    )
    expect(
        "episode a week later",
        HomeRows.gotNewEpisode("2026-11-01T20:00:00", "2026-11-08T20:00:00"),
        true,
    )
    // ONE HOUR LATER ON THE SAME DAY IS NOT AN EPISODE. Both sites post a show
    // and then fill its episode links in over the following hours.
    expect(
        "one hour later, same day -> still the release",
        HomeRows.gotNewEpisode("2026-12-01T10:00:00", "2026-12-01T11:00:00"),
        false,
    )
    expect(
        "59 minutes later",
        HomeRows.gotNewEpisode("2026-12-01T10:00:00", "2026-12-01T10:59:00"),
        false,
    )
    // The next day, but only minutes later (23:50 -> 00:10): still one upload.
    expect(
        "next day but 20 minutes later",
        HomeRows.gotNewEpisode("2026-12-01T23:50:00", "2026-12-02T00:10:00"),
        false,
    )
    expect(
        "next day, an hour later",
        HomeRows.gotNewEpisode("2026-12-10T21:00:58", "2026-12-11T00:36:13"),
        true,
    )
    // ToonWorld4All stamps can be EARLIER than the post date.
    expect(
        "update before the date",
        HomeRows.gotNewEpisode("2026-12-09T20:00:57", "2026-12-09T19:57:57"),
        false,
    )
    expect("no update stamp", HomeRows.gotNewEpisode("2026-12-01T10:00:00", ""), false)
    expect("no date", HomeRows.gotNewEpisode("", "2026-12-01T10:00:00"), true)
    expect("unreadable stamps, different", HomeRows.gotNewEpisode("garbage", "2026-12-01T10:00:00"), true)
    expect("unreadable stamps, identical", HomeRows.gotNewEpisode("garbage", "garbage"), false)
    expect("year boundary", HomeRows.gotNewEpisode("2025-12-31T23:30:00", "2026-01-01T00:30:00"), true)
    expect("leap day", HomeRows.gotNewEpisode("2024-02-28T12:00:00", "2024-02-29T12:00:00"), true)

    println("== the two rows never share a card ==")
    expect(
        "a release is dropped from the episode row",
        HomeRows.episodesWithoutReleases(listOf(1, 2, 3), listOf(2)) { it },
        listOf(1, 3),
    )
    expect(
        "episode order is kept",
        HomeRows.episodesWithoutReleases(listOf(5, 4, 3, 2), listOf(4)) { it },
        listOf(5, 3, 2),
    )
    expect(
        "no releases -> episode row unchanged",
        HomeRows.episodesWithoutReleases(listOf(1, 2), emptyList()) { it },
        listOf(1, 2),
    )
    expect(
        "no episodes -> empty",
        HomeRows.episodesWithoutReleases(emptyList(), listOf(1)) { it },
        emptyList<Int>(),
    )
    expect(
        "every episode is a release -> empty",
        HomeRows.episodesWithoutReleases(listOf(1, 2), listOf(1, 2)) { it },
        emptyList<Int>(),
    )
    expect(
        "a release not in the episode row removes nothing",
        HomeRows.episodesWithoutReleases(listOf(1, 2), listOf(9)) { it },
        listOf(1, 2),
    )

    println("== one card, one row ==")
    expect(
        "brand-new post -> release",
        HomeRows.rowOf("2026-12-12T19:31:13", "2026-12-12T19:31:25"),
        HomeRows.Row.RELEASE,
    )
    // THE ORIGINAL REGRESSION, now the other way round: ToonWorld4All's newest
    // upload of 2026-12-12 was finished five hours after its post date, SAME
    // DAY. It is a brand-new anime, so it belongs to New Releases.
    expect(
        "newest T4A upload finished 5h later, same day -> release",
        HomeRows.rowOf("2026-12-12T15:30:23", "2026-12-12T20:37:20"),
        HomeRows.Row.RELEASE,
    )
    expect(
        "Ranma S3 (posted 22:30, finished 23:32) -> release",
        HomeRows.rowOf("2026-12-12T22:30:57", "2026-12-12T23:32:15"),
        HomeRows.Row.RELEASE,
    )
    expect(
        "Devil's Crest (same day, 3h later) -> release",
        HomeRows.rowOf("2026-12-11T17:30:11", "2026-12-11T20:32:29"),
        HomeRows.Row.RELEASE,
    )
    // A real second episode lands on a later day.
    expect(
        "Exiled Heavy Knight (next day) -> episode",
        HomeRows.rowOf("2026-12-10T21:00:58", "2026-12-11T00:36:13"),
        HomeRows.Row.EPISODE,
    )
    expect(
        "Blue Box S2 (posted Oct 4, updated Nov 22) -> episode",
        HomeRows.rowOf("2026-10-04T14:00:22", "2026-11-22T18:52:32"),
        HomeRows.Row.EPISODE,
    )
    expect(
        "The Apothecary Diaries S3 (4 min later) -> release",
        HomeRows.rowOf("2026-12-11T21:00:47", "2026-12-11T21:04:40"),
        HomeRows.Row.RELEASE,
    )

    println("== an episode must actually be new ==")
    // A fixed "now": 2026-12-12T00:00:00.
    val now = HomeRows.stampMinutes("2026-12-12T00:00:00") ?: 0L
    expect("episode added 7 days ago", HomeRows.isRecent("2026-12-05T18:18:52", now), true)
    expect("episode added 29 days ago", HomeRows.isRecent("2026-11-13T23:31:24", now), true)
    expect("episode added 31 days ago", HomeRows.isRecent("2026-11-11T18:45:11", now), false)
    // The real junk that padded the row: a 2024 post edited in late 2026.
    expect("2-year-old pack re-upload", HomeRows.isRecent("2026-11-11T18:45:11", now), false)
    expect("unreadable stamp keeps the card", HomeRows.isRecent("garbage", now), true)
    expect("stamp ahead of the device clock", HomeRows.isRecent("2026-12-20T10:00:00", now), true)

    println("== live AnimeDubHindi cards (2026-12-09) ==")
    // Real stamps from the site: the two rows used to be identical.
    expect(
        "The Detective is Already Dead S2 -> release only",
        HomeRows.gotNewEpisode("2026-12-09T17:53:06", "2026-12-09T17:53:17"),
        false,
    )
    expect(
        "JoJo S6 (same day, 7h later) -> release",
        HomeRows.gotNewEpisode("2026-12-04T13:55:37", "2026-12-04T21:18:20"),
        false,
    )
    expect(
        "Oggy S3-9 (same day, 4h later) -> release",
        HomeRows.gotNewEpisode("2026-12-05T13:31:57", "2026-12-05T18:18:52"),
        false,
    )
    expect(
        "Attack on Titan S4 (Nov 9 post, Nov 13 update) -> episode",
        HomeRows.gotNewEpisode("2026-11-09T22:49:18", "2026-11-13T23:31:24"),
        true,
    )
    expect(
        "Overgeared (41h later) -> new episode",
        HomeRows.gotNewEpisode("2026-11-29T20:23:26", "2026-12-01T13:31:19"),
        true,
    )

    println()
    println(if (failures == 0) "PASS — $checks checks" else "FAIL — $failures of $checks checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
