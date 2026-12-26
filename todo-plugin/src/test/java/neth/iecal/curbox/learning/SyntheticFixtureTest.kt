package neth.iecal.curbox.learning

import neth.iecal.todo.LearningFailure
import neth.iecal.todo.Subject
import org.junit.Assert.*
import org.junit.Test

class SyntheticFixtureTest {
    @Test fun `legacy time fields are ignored`() {
        val fixture = SyntheticFixture.parse("""{"revision":"r","children":[{"name":"Child1","users":{"MATH":"user1"}}],"reports":[{"user":"user1","subject":"MATH","date":"20261106","count":2,"minutes":1,"seconds":"ignored"}]}""")
        assertEquals(2, fixture.report("user1", Subject.MATH, "20261106").count)
    }

    @Test fun `fixture exposes synthetic category durations`() {
        val fixture = SyntheticFixture.parse("""{"revision":"r","children":[{"name":"Child1","users":{"MATH":"user1"}}],"reports":[{"user":"user1","subject":"MATH","date":"20261106","count":2,"learningSecondsByCategory":{"course":30,"etc":999}}]}""")
        assertEquals(mapOf("course" to java.math.BigDecimal("30"), "etc" to java.math.BigDecimal("999")), fixture.report("user1", Subject.MATH, "20261106").learningSecondsByCategory)
    }

    @Test fun `an authentication failure refuses the session`() {
        val fixture = SyntheticFixture.parse("""{"revision":"r","children":[{"name":"Child1","users":{"MATH":"user1"}}],"reports":[{"user":"user1","subject":"MATH","date":"20261106","failure":"AUTHENTICATION"}]}""")
        val failure = runCatching { fixture.report("user1", Subject.MATH, "20261106") }.exceptionOrNull()
        assertTrue((failure as neth.iecal.todo.TodoApiException).authenticationRequired)
    }

    @Test fun `a delayed report answers only after its delay`() {
        val fixture = SyntheticFixture.parse("""{"revision":"r","children":[{"name":"Child1","users":{"MATH":"user1"}}],"reports":[{"user":"user1","subject":"MATH","date":"20261106","count":2,"delayMillis":300},{"user":"user1","subject":"MATH","date":"20261107","failure":"NETWORK","delayMillis":300}]}""")
        val started = System.nanoTime()
        assertEquals(2, fixture.report("user1", Subject.MATH, "20261106").count)
        assertTrue(runCatching { fixture.report("user1", Subject.MATH, "20261107") }.isFailure)
        assertTrue(System.nanoTime() - started >= 550_000_000L)
    }

    @Test fun configuredReportsAndFailuresAreDistinct() {
        val fixture = SyntheticFixture.parse("""{"revision":"run1","children":[{"name":"Child1","users":{"MATH":"user1"}}],"reports":[{"user":"user1","subject":"MATH","date":"20261106","count":2,"minutes":4},{"user":"user1","subject":"MATH","date":"20261107","failure":"NETWORK"}]}""")
        assertEquals(2, fixture.report("user1", Subject.MATH, "20261106").count)
        assertEquals(LearningFailure.NETWORK, runCatching { fixture.report("user1", Subject.MATH, "20261107") }.exceptionOrNull().let { (it as neth.iecal.todo.TodoApiException).kind })
        assertTrue(runCatching { fixture.report("user1", Subject.MATH, "20261108") }.isFailure)
        assertTrue(runCatching { SyntheticFixture.parse("{}") }.isFailure)
    }
}
