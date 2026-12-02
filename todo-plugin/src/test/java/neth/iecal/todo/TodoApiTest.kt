package neth.iecal.todo

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class TodoApiTest {
    @Test fun `malformed child metadata is an api failure`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[false]}"""))
        server.start()
        try {
            assertThrows(TodoApiException::class.java) { HttpTodoApi(server.url("/").toString()).catalog(TodoSession("123", "synthetic")) }
        } finally { server.shutdown() }
    }

    @Test fun `report uses subject route and counts activities`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[{},{}]}}}"""))
        server.start()
        try {
            val report = HttpTodoApi(server.url("/").toString()).report(TodoSession("123", "synthetic"), Subject.MATH, "child", "20261105")
            val request = server.takeRequest()
            assertEquals("/v4/todoschool/report/daily/math", request.path)
            assertEquals("Bearer synthetic", request.getHeader("Authorization"))
            assertEquals(DailyReport(2), report)
        } finally { server.shutdown() }
    }

    @Test fun `historical duration shape reaches award rounding through HTTP`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"ko"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"math"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"dailyCourse":[{}]},"learningSecondsByCategory":{"course":15.25,"etc":"ignored"}}}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[{},{}]},"learningSecondsByCategory":{"course":"14.75"}}}"""))
        server.start()
        try {
            val api = HttpTodoApi(server.url("/").toString())
            assertEquals(1L, TodoAwardLookup(api).minutes(TodoSession("123", "synthetic"), "Child", "20261105"))
            repeat(3) { server.takeRequest() }
            val korean = server.takeRequest()
            val math = server.takeRequest()
            assertEquals("/v4/todoschool/report/daily/hangeul", korean.path)
            assertEquals("/v4/todoschool/report/daily/math", math.path)
            assertTrue(korean.body.readUtf8().contains("\"yyyymmdd\":\"20261105\""))
            assertTrue(math.body.readUtf8().contains("\"yyyymmdd\":\"20261105\""))
        } finally { server.shutdown() }
    }

    @Test fun `HTTP report preserves count while rejecting absent or malformed durations`() {
        val server = MockWebServer()
        val durations = listOf("", ",\"minutes\":4", ",\"learningSecondsByCategory\":null", ",\"learningSecondsByCategory\":[]", ",\"learningSecondsByCategory\":{\"ok\":30,\"bad\":true}", ",\"learningSecondsByCategory\":{\"bad\":-1}")
        durations.forEach { server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[{}]}$it}}""")) }
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[]},"learningSecondsByCategory":{}}}"""))
        server.start()
        try {
            val api = HttpTodoApi(server.url("/").toString())
            val session = TodoSession("123", "synthetic")
            durations.forEach { assertEquals(DailyReport(1), api.report(session, Subject.MATH, "child", "20261105")) }
            assertEquals(DailyReport(0, emptyMap()), api.report(session, Subject.MATH, "child", "20261105"))
        } finally { server.shutdown() }
    }

    @Test fun `a day without learning is a zero report while other rejections still fail`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":false,"errorCode":"CR01"}"""))
        server.enqueue(MockResponse().setBody("""{"result":false,"errorCode":"CSE99"}"""))
        server.start()
        try {
            val api = HttpTodoApi(server.url("/").toString())
            val session = TodoSession("123", "synthetic")
            assertEquals(DailyReport(0, emptyMap()), api.report(session, Subject.ENGLISH, "child", "20261202"))
            assertEquals(LearningFailure.SERVER, assertThrows(TodoApiException::class.java) { api.report(session, Subject.ENGLISH, "child", "20261202") }.kind)
        } finally { server.shutdown() }
    }

    @Test fun `a subject without learning adds no minutes to the award lookup`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"ko"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"math"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[]}"""))
        server.enqueue(MockResponse().setBody("""{"result":false,"errorCode":"CR01"}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[{}]},"learningSecondsByCategory":{"course":120}}}"""))
        server.start()
        try {
            assertEquals(2L, TodoAwardLookup(HttpTodoApi(server.url("/").toString())).minutes(TodoSession("123", "synthetic"), "Child", "20261202"))
        } finally { server.shutdown() }
    }

    @Test fun `one malformed subject fails the whole HTTP award lookup`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"ko"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"math"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"dailyCourse":[]},"learningSecondsByCategory":{"course":60}}}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"contentsHistory":{"daily":[{}]},"learningSecondsByCategory":{"course":"bad"}}}"""))
        server.start()
        try {
            val failure = assertThrows(TodoApiException::class.java) {
                TodoAwardLookup(HttpTodoApi(server.url("/").toString())).minutes(TodoSession("123", "synthetic"), "Child", "20261105")
            }
            assertEquals(LearningFailure.INVALID_DATA, failure.kind)
        } finally { server.shutdown() }
    }

    @Test fun `catalog combines subject specific users and rejects failed metadata`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"ko"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":"Child","userId":"math"}]}"""))
        server.enqueue(MockResponse().setBody("""{"result":false}"""))
        server.start()
        try {
            val api = HttpTodoApi(server.url("/").toString())
            assertThrows(TodoApiException::class.java) { api.catalog(TodoSession("123", "synthetic")) }
        } finally { server.shutdown() }
    }

    @Test fun `sign in sends required fields and accepts session id`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"sessionId":"synthetic","accountId":"123"}}"""))
        server.start()
        try {
            val session = HttpTodoApi(server.url("/").toString()).signIn("sample", "sample")
            val request = server.takeRequest()
            assertEquals("/v3/account/signin", request.path)
            assertTrue(request.body.readUtf8().contains("\"accountType\":\"personal\""))
            assertEquals("synthetic", session.token)
            assertEquals("123", session.accountId)
        } finally { server.shutdown() }
    }
}




class TodoValidationTest {
    @Test fun `numeric child name is rejected`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":[{"name":123,"userId":"x"}]}"""))
        server.start()
        try {
            assertThrows(TodoApiException::class.java) { HttpTodoApi(server.url("/").toString()).catalog(TodoSession("123", "synthetic")) }
        } finally { server.shutdown() }
    }

    @Test fun `session text does not expose token`() {
        assertFalse(TodoSession("account", "synthetic-secret").toString().contains("synthetic-secret"))
    }
}

class TodoSigninValidationTest {
    @Test fun `numeric account identifier is invalid data`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"result":true,"data":{"accountId":123,"authToken":"sample"}}"""))
        server.start()
        try {
            val failure = assertThrows(TodoApiException::class.java) { HttpTodoApi(server.url("/").toString()).signIn("sample", "sample") }
            assertEquals(LearningFailure.INVALID_DATA, failure.kind)
        } finally { server.shutdown() }
    }
}
