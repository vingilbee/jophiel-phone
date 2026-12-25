package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Where on a route a walk puts them, and which way they go. */
internal class RouteFollowTest : SimulatedWalks() {
  @Test
  fun theRouteWalkedIsWithIt_onTheRightStep() {
    for (course in real()) for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) }
      check("walked", course, a, seen)
      assertTrue(share(seen) { it.place.step == course.step(it.truth.along) } >= a.step)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } <= 0.01)
      // A turn is said from this: where they are right after the start and long into the walk alike.
      val near = seen.filter { course.toTurn(it.truth.along) < 30 && it.place.step == course.step(it.truth.along) }
      assertTrue(near.map { abs(it.place.toTurnM - course.toTurn(it.truth.along)) }.at(0.5) <= a.half + 1)
    }
  }

  @Test
  fun turnedRoundShowsAsAgainst() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, 250.0, 100.0)
      val turned = walk.indexOfFirst { it.along > 248 }
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }.filter { it.truth.s > turned + a.turnedAfter }
      check("turned back", course, a, seen)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } >= 0.8)
      assertTrue(share(seen) { it.place.going == Going.WITH } <= 0.03)
    }
  }

  @Test
  fun offTheWrongWayFromTheStart() {
    for (course in real()) for (a in asked.take(2)) {
      val seen = seeds.flatMap { follow(course, walk(0.0, -90.0), a.error, it) }
      check("wrong way", course, a, seen)
      assertTrue(share(seen.filter { it.truth.s > a.turnedAfter }) { it.place.going == Going.AGAINST } >= 0.9)
      assertTrue(share(seen) { it.place.going == Going.WITH } <= 0.02)
      assertTrue(seen.filter { it.truth.along < -80 }.map { it.place.offM }.at(0.5) > 50)
    }
  }

  @Test
  fun standingIsStoppedOrNotKnown_neverWalking() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, 200.0, 200.0, wait = 120)
      val stood = walk.indexOfFirst { it.along > 198 }
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }.filter { it.truth.s > stood + a.turnedAfter }
      check("standing", course, a, seen)
      assertTrue(share(seen) { it.place.going == Going.WITH || it.place.going == Going.AGAINST } <= 0.05)
      if (a.error == 5.0) assertTrue(share(seen) { it.place.going == Going.STOPPED } >= 0.9)
    }
  }

  @Test
  fun notMovedYetIsNeverAWay() {
    for (course in real()) {
      val seen = seeds.flatMap { follow(course, walk(0.0, 0.0, wait = 90), 10.0, it) }
      assertTrue(share(seen) { it.place.going == Going.WITH || it.place.going == Going.AGAINST } <= 0.05)
      assertNull(seen.first().place.going)
    }
  }

  @Test
  fun jumpsAndGapsDontMoveThem() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, course.length)
      check("jumps", course, a, seeds.flatMap { follow(course, walk, a.error, it, jump = { s -> s % 60 in 40..43 }) }.filter { it.truth.s % 60 !in 40..43 })
      // A minute without GPS: walked on, found again within ten seconds.
      val after = seeds.flatMap { follow(course, walk, a.error, it, drop = { s -> s in 100..160 }) }.filter { it.truth.s > 170 }
      check("gap", course, a, after)
      assertTrue(share(after) { it.place.going == Going.AGAINST } <= 0.01)
    }
  }

  @Test
  fun theSameStreetTwiceIsToldApartByHowTheyGotThere() {
    // Up a street, round a block and back down the same street, past where they began.
    val course = made("twice", 0 to 0, 0 to 300, 80 to 300, 80 to 200, 0 to 200, 0 to -120)
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) }
      check("twice", course, a, seen)
      assertTrue(share(seen) { it.place.step == course.step(it.truth.along) } >= a.step)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } <= 0.03)
    }
    // Straight there and back: turning round where the route does is with it, before that against it.
    val back = made("there, back", 0 to 0, 0 to 250, 0 to 0)
    val with = seeds.flatMap { follow(back, walk(0.0, back.length), 10.0, it) }.filter { it.truth.along > 330 }
    report("on it", back, 10.0, with)
    assertTrue(share(with) { it.place.step == 1 && it.place.going == Going.WITH } >= 0.85)
    val early = seeds.flatMap { follow(back, walk(0.0, 120.0, 20.0), 10.0, it) }.filter { it.truth.s > 92 + 45 }
    report("early", back, 10.0, early)
    assertTrue(share(early) { it.place.step == 0 && it.place.going == Going.AGAINST } >= 0.85)
  }

  @Test
  fun theOtherWayAtAForkIsOffTheRoute() {
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300)
    // Straight on where the route turns right.
    val walk = walk(0.0, 150.0).let { up -> up + (1..90).map { Moment(up.size - 1 + it, up.last().along, 0.0 to 1.3 * it) } }
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }
      val gone = seen.filter { it.truth.aside.second > 60 }
      assertTrue(gone.map { abs(it.place.offM - it.truth.aside.second) }.at(0.5) <= a.error)
      println("fork %.0f m: off by %s; %s".format(a.error, listOf(20, 40, 60, 80, 100).joinToString { m -> "$m→%.0f".format(seen.filter { s -> abs(s.truth.aside.second - m) < 2 }.map { it.place.offM }.at(0.5)) },
        (Going.entries + null).joinToString(" ") { g -> "$g %.0f%%".format(100 * share(gone) { it.place.going == g }) }))
    }
  }

  @Test
  fun aCutCornerIsFoundAgain() {
    val course = made("cut", 0 to 0, 0 to 100, 200 to 100, 200 to 0, 400 to 0)
    // Across the block, from the first street to the last one, then on along the route.
    val across = (1..154).map { Moment(it, 0.0, 1.3 * it to 0.0) }
    val on = walk(400.0, 600.0).map { Moment(it.s + 155, it.along) }
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, across + on, a.error, it) }.filter { it.truth.s > 155 + 45 }
      check("cut corner", course, a, seen)
    }
  }

  @Test
  fun whatItCallsSureIsRight() {
    val seen = real().flatMap { course -> asked.flatMap { a -> seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) } } }
    val sure = seen.filter { it.place.sure >= 0.9 }
    println("sure in %.0f%%, wrong by over 50 m in %.2f%% of those, %.2f%% of all".format(100.0 * sure.size / seen.size,
      100 * share(sure) { abs(it.place.alongM - it.truth.along) > 50 }, 100 * share(seen) { abs(it.place.alongM - it.truth.along) > 50 }))
    assertTrue(share(sure) { abs(it.place.alongM - it.truth.along) > 50 } <= 0.002)
  }

  @Test
  fun metresToAnyTurnAhead_andAnOlderFixIsNothing() {
    val course = made("plain", 0 to 0, 0 to 100, 100 to 100, 100 to 200)
    val follow = RouteFollow(course.route)
    fun fix(s: Int, x: Double, y: Double) = course.point(x, y).let { follow.fix(Fix(s * 1000L, it.lat, it.lng, 4.0)) }
    var place = fix(0, 0.0, 0.0)!!
    for (s in 1..40) place = fix(s, 0.0, 1.3 * s)!!
    assertEquals(0, place.step)
    assertEquals(48.0, place.toTurnM, 5.0)
    assertEquals(148.0, follow.toTurn(place, 2), 5.0)
    assertNull(fix(40, 0.0, 0.0))
    assertNull(fix(12, 0.0, 0.0))
    // Hours later, somewhere else on it: found there, and not yet a way.
    val later = fix(9_000, 100.0, 150.0)!!
    assertEquals(2, later.step)
    assertNull(later.going)
  }

  @Test
  fun aLongRouteIsPlacedFastEnough() {
    val course = made("long", 0 to 0, 0 to 4000, 4000 to 4000, 4000 to 8000)
    val walk = walk(0.0, 260.0)
    val began = System.nanoTime()
    val seen = follow(course, walk, 10.0, 1)
    val each = (System.nanoTime() - began) / 1e6 / seen.size
    println("12 km: %.1f ms a fix".format(each))
    assertTrue(each < 100)
  }
}
