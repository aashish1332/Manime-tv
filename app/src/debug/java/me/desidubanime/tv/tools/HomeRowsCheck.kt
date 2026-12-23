package me.desidubanime.tv.tools

import me.desidubanime.tv.util.HomeRows

/**
 * Standalone check for [HomeRows] — the rule behind the two home rows.
 * DEBUG SOURCE SET on purpose: it never ships in a release APK and needs no
 * test dependency.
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

/** A card as the feed holds it: release date, newest episode date. */
private data class Card(val id: Int, val releasedAt: String, val episodeAt: String)

private fun cards(vararg c: Card): List<Card> = c.toList()

private fun split(
    all: List<Card>,
    releaseCount: Int = 12,
    episodeCount: Int = 20,
): HomeRows.Split<Card> = HomeRows.split(
    all = all,
    id = { it.id },
    releasedAt = { it.releasedAt },
    latestEpisodeAt = { it.episodeAt },
    releaseCount = releaseCount,
    episodeCount = episodeCount,
)

private fun ids(list: List<Card>): List<Int> = list.map { it.id }

fun main() {
    println("== each row is built from its own date ==")
    // 1: released 12-01, newest episode 12-13 (an ongoing show — the card the
    //    old rule put in New Episodes even though it was a recent release).
    // 2: released 12-12, one episode on 12-12 (brand new).
    // 3: released 11-01, newest episode 12-14 (an old show with the newest episode).
    val live = cards(
        Card(1, "2026-12-01T13:16:34", "2026-12-13T21:37:32"),
        Card(2, "2026-12-12T20:51:51", "2026-12-12T19:57:15"),
        Card(3, "2026-11-01T18:00:00", "2026-12-14T09:00:00"),
    )
    expect(
        "releases = newest RELEASE first, even when an older one has the newest episode",
        ids(split(live).releases),
        listOf(2, 1, 3),
    )
    expect(
        "episodes = newest EPISODE first, any anime",
        ids(split(live).episodes),
        listOf(3, 1, 2),
    )
    expect(
        "a card with the newest episode stays at its release position",
        ids(split(live, releaseCount = 2).releases),
        listOf(2, 1),
    )
    expect(
        "the release row never holds an old release because of a new episode",
        split(live, releaseCount = 2).releases.any { it.id == 3 },
        false,
    )
    // THE REPORTED BUG, both directions:
    expect(
        "a recent release with a later episode is NOT only in New Episodes",
        ids(split(live).releases).contains(1),
        true,
    )
    expect(
        "a brand-new anime IS in both rows (its first episode is its newest)",
        ids(split(live).releases).contains(2) && ids(split(live).episodes).contains(2),
        true,
    )
    expect(
        "rows may overlap — no card is removed from either",
        ids(split(live).episodes).size,
        3,
    )

    println("== the release row ignores episode stamps entirely ==")
    // Same release dates, episodes swapped: the release row must not move.
    val a = cards(
        Card(10, "2026-12-10T10:00:00", "2026-12-10T10:05:00"),
        Card(11, "2026-12-11T10:00:00", "2026-12-11T10:05:00"),
        Card(12, "2026-12-12T10:00:00", "2026-12-01T10:05:00"),
    )
    val b = cards(
        Card(10, "2026-12-10T10:00:00", "2026-12-14T10:05:00"),
        Card(11, "2026-12-11T10:00:00", "2026-12-14T10:06:00"),
        Card(12, "2026-12-12T10:00:00", "2026-12-14T10:07:00"),
    )
    expect("release order does not change with episode stamps", ids(split(a).releases), ids(split(b).releases))
    expect("episode order does follow episode stamps", ids(split(a).episodes) != ids(split(b).episodes), true)

    println("== caps and order ==")
    expect("release row is capped", split(live, releaseCount = 1).releases.size, 1)
    expect("episode row is capped", split(live, episodeCount = 2).episodes.size, 2)
    expect("no releases wanted -> empty", split(live, releaseCount = 0).releases, emptyList<Card>())
    expect("no episodes wanted -> empty", split(live, episodeCount = 0).episodes, emptyList<Card>())
    expect("empty page -> both empty", split(emptyList()).let { it.releases.isEmpty() && it.episodes.isEmpty() }, true)
    expect("one card -> in both rows", split(cards(live[0])).let { it.releases.size == 1 && it.episodes.size == 1 }, true)

    println("== a tie is decided the same way every time ==")
    val tie = cards(
        Card(21, "2026-12-12T10:00:00", "2026-12-12T10:00:00"),
        Card(22, "2026-12-12T10:00:00", "2026-12-12T10:00:00"),
        Card(20, "2026-12-12T10:00:00", "2026-12-12T10:00:00"),
    )
    expect("release tie -> id order", ids(split(tie).releases), listOf(20, 21, 22))
    expect("episode tie -> id order", ids(split(tie).episodes), listOf(20, 21, 22))

    println("== a stamp that does not parse keeps its card, at the bottom ==")
    val junk = cards(
        Card(31, "garbage", "2026-12-12T10:00:00"),
        Card(32, "2026-12-13T10:00:00", ""),
        Card(33, "2026-12-11T10:00:00", "2026-12-11T10:00:00"),
    )
    expect("unreadable release stamp sorts last", ids(split(junk).releases), listOf(32, 33, 31))
    expect("missing episode stamp sorts last", ids(split(junk).episodes), listOf(31, 33, 32))

    println("== live AnimeDubHindi stamps (2026-12-14) ==")
    // The site's own post stamps: the episode page of Classroom S4 moved on
    // 2026-12-13 while the anime post still says 2026-12-01.
    val adh = cards(
        Card(101, "2026-12-14T13:32:40", "2026-12-14T14:22:49"), // Slime movie
        Card(102, "2026-12-13T20:25:58", "2026-12-13T22:50:55"), // Overgeared
        Card(103, "2026-12-01T13:16:34", "2026-12-13T21:37:32"), // Classroom S4
        Card(104, "2026-12-13T19:52:26", "2026-12-13T19:51:57"), // Timid Noble Girl
    )
    expect(
        "ADH: releases by post date",
        ids(split(adh, releaseCount = 3).releases),
        listOf(101, 102, 104),
    )
    expect(
        "ADH: Classroom S4 is a new EPISODE, not a new release",
        ids(split(adh, releaseCount = 3).releases).contains(103),
        false,
    )
    expect(
        "ADH: Classroom S4 heads the episode row",
        ids(split(adh).episodes).take(2),
        listOf(101, 102),
    )
    expect(
        "ADH: episode order is by episode stamp",
        ids(split(adh).episodes),
        listOf(101, 102, 103, 104),
    )

    println("== release date = earliest first-upload evidence ==")
    // ADH dates the post on the day the LAST episode lands (live 2026-12-23:
    // The Detective Is Already Dead S2, post 12-23, episode page 10-28).
    expect(
        "earliest of finale-dated post and first-episode page date",
        HomeRows.earliest("2026-12-23T18:06:00", "2026-10-28T18:15:00"),
        "2026-10-28T18:15:00",
    )
    expect(
        "missing episode-page date -> post date stays",
        HomeRows.earliest("2026-12-23T18:06:00", ""),
        "2026-12-23T18:06:00",
    )
    expect(
        "missing post date -> episode-page date stays",
        HomeRows.earliest("", "2026-10-28T18:15:00"),
        "2026-10-28T18:15:00",
    )
    expect("no dates -> empty", HomeRows.earliest("", ""), "")
    expect(
        "junk date is ignored",
        HomeRows.earliest("garbage", "2026-10-28T18:15:00"),
        "2026-10-28T18:15:00",
    )
    // T4A also dates the post on the finale (live 2026-12-23: Detective S2 post
    // 12-23 19:05, its 2x1 page 10-28 14:32 after the .000Z is trimmed).
    expect(
        "T4A: earliest of finale-dated post and first episode page date",
        HomeRows.earliest("2026-12-23T19:05:57", "2026-10-28T14:32:17"),
        "2026-10-28T14:32:17",
    )
    // A season finished today (post dated today) must not push a show whose
    // first episode is from October to the front of New Releases.
    val finished = cards(
        Card(201, HomeRows.earliest("2026-12-23T18:06:00", "2026-10-28T18:15:00"), "2026-12-23T18:39:00"),
        Card(202, "2026-12-22T20:45:00", "2026-12-23T00:39:00"),
        Card(203, "2026-12-20T16:38:00", "2026-12-23T22:14:00"),
    )
    expect(
        "a season finished today sorts by its first episode, not its finale",
        ids(split(finished, releaseCount = 2).releases),
        listOf(202, 203),
    )

    println()
    println(if (failures == 0) "PASS — $checks checks" else "FAIL — $failures of $checks checks")
    if (failures != 0) kotlin.system.exitProcess(1)
}
