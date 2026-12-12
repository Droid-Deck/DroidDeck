package com.droiddeck.launcher.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProtonLatestCacheConcurrencyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun concurrentMutationsRereadAndPreserveOtherSourceRows() {
        val file = temp.newFile("proton-latest.json").apply { writeText("{}") }
        val firstEntered = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val finishFirst = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val first = workers.submit {
                ProtonExtras.mutateLatest(file) { latest ->
                    firstEntered.countDown()
                    assertTrue(finishFirst.await(5, TimeUnit.SECONDS))
                    latest.put("source-a", JSONObject().put("tag", "v1"))
                }
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val second = workers.submit {
                secondStarted.countDown()
                ProtonExtras.mutateLatest(file) { latest ->
                    latest.put("source-b", JSONObject().put("tag", "v2"))
                }
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            org.junit.Assert.assertThrows(TimeoutException::class.java) { second.get(150, TimeUnit.MILLISECONDS) }
            finishFirst.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)

            val saved = JSONObject(file.readText())
            assertEquals("v1", saved.getJSONObject("source-a").getString("tag"))
            assertEquals("v2", saved.getJSONObject("source-b").getString("tag"))
        } finally {
            finishFirst.countDown()
            workers.shutdownNow()
        }
    }
}
