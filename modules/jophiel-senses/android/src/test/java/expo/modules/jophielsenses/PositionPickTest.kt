package expo.modules.jophielsenses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PositionPickTest {
  @Test
  fun aRoughFirstOneWaitsForAGoodOne() {
    val pick = PositionPick<String>()
    assertFalse(pick.take("rough", 98f))
    assertTrue(pick.take("good", 2f))
    assertEquals("good", pick.best)
  }

  @Test
  fun noGoodOne_theBestIsKept_theNewestOfEquals() {
    val pick = PositionPick<String>()
    assertFalse(pick.take("a", 60f))
    assertFalse(pick.take("b", 35f))
    assertFalse(pick.take("c", 80f))
    assertEquals("b", pick.best)
    assertFalse(pick.take("d", 35f))
    assertEquals("d", pick.best)
  }

  @Test
  fun aGoodFirstOneIsTakenAtOnce() {
    assertTrue(PositionPick<String>().take("good", 12f))
  }
}
