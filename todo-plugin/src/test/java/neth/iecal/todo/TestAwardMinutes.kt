package neth.iecal.todo

import kotlinx.coroutines.runBlocking

/** Looks up with [session] stored, which is where the recovering client reads its token. */
internal fun awardMinutes(api: TodoApi, session: TodoSession, childName: String, date: String,
                          expectedSubjects: Map<Subject, String>? = null): Long {
    val store = MemoryLearningStore()
    store.writeSession("ref", session)
    store.authTransaction { it.copy(sessionRef = "ref") to Unit }
    val lookup = TodoAwardLookup(RecoveringTodoApi(api, store, System::currentTimeMillis))
    return runBlocking { lookup.minutes(session, childName, date, expectedSubjects) }
}
