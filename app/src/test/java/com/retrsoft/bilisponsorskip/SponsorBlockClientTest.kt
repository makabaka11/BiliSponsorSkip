package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Test

class SponsorBlockClientTest {
    private val client = SponsorBlockClient()

    @Test
    fun keepsCurrentCidSkippableSegmentsAndTheirCategories() {
        val result = client.parseSegments(
            json = """
                [
                  {
                    "videoID": "BV17x411w7KC",
                    "segments": [
                      {"segment":[10.5,20.25],"cid":"123","UUID":"keep","category":"sponsor","actionType":"skip"},
                      {"segment":[1,2],"cid":"999","UUID":"other-part","category":"sponsor","actionType":"skip"},
                      {"segment":[3,4],"cid":"123","UUID":"intro","category":"intro","actionType":"skip"},
                      {"segment":[5,6],"cid":"123","UUID":"unknown-action","category":"sponsor","actionType":"chapter"}
                    ]
                  }
                ]
            """.trimIndent(),
            bvid = "BV17x411w7KC",
            cid = "123",
        )

        assertEquals(2, result.size)
        assertEquals(3_000, result[0].startMs)
        assertEquals("intro", result[0].category)
        assertEquals(10_500, result[1].startMs)
        assertEquals(20_250, result[1].endMs)
        assertEquals("keep", result[1].uuid)
        assertEquals("sponsor", result[1].category)
    }

    @Test
    fun parsesVotesAndBuildsCompatibleSubmissionPayload() {
        val parsed = client.parseSegments(
            """[{"videoID":"BV1test","segments":[{"segment":[1,2],"cid":"7","UUID":"u","category":"sponsor","actionType":"skip","votes":4}]}]""",
            "BV1test",
            "7",
        )
        assertEquals(4, parsed.single().votes)

        val body = client.createSubmitPayload(
            bvid = "BV1test",
            cid = "7",
            userId = "a".repeat(36),
            category = "intro",
            startMs = 1_234,
            endMs = 5_678,
            durationMs = 60_000,
        )
        assertEquals("BV1test", body.getString("videoID"))
        assertEquals("7", body.getString("cid"))
        assertEquals(60.0, body.getDouble("videoDuration"), 0.0)
        val segment = body.getJSONArray("segments").getJSONObject(0)
        assertEquals("intro", segment.getString("category"))
        assertEquals("skip", segment.getString("actionType"))
        assertEquals(1.234, segment.getJSONArray("segment").getDouble(0), 0.0)
        assertEquals(5.678, segment.getJSONArray("segment").getDouble(1), 0.0)
        assertEquals(36, segment.getString("UUID").length)
    }

    @Test
    fun submitsJumpscaresAsMuteSegments() {
        assertEquals("mute", submissionActionType("jumpscare"))
        assertEquals("full", submissionActionType("exclusive_access"))
        assertEquals("poi", submissionActionType("poi_highlight"))
        assertEquals("skip", submissionActionType("sponsor"))
        assertEquals("skip", submissionActionType("padding"))
        assertEquals("skip", submissionActionType("music_offtopic"))

        val body = client.createSubmitPayload(
            bvid = "BV1test",
            cid = "7",
            userId = "a".repeat(36),
            category = "jumpscare",
            startMs = 1_000,
            endMs = 2_000,
            durationMs = 60_000,
        )
        assertEquals("mute", body.getJSONArray("segments").getJSONObject(0).getString("actionType"))
    }

    @Test
    fun buildsWholeVideoAndPointSubmissionPayloadsInUpstreamShapes() {
        val fullBody = client.createSubmitPayload(
            "BV1test", "7", "a".repeat(36), "exclusive_access", 12_000, 34_000, 60_000,
        )
        val full = fullBody.getJSONArray("segments").getJSONObject(0)
        assertEquals("full", full.getString("actionType"))
        assertEquals("exclusive_access", full.getString("category"))
        assertEquals(0.0, full.getJSONArray("segment").getDouble(0), 0.0)
        assertEquals(0.0, full.getJSONArray("segment").getDouble(1), 0.0)
        assertEquals(2, full.getJSONArray("segment").length())

        val pointBody = client.createSubmitPayload(
            "BV1test", "7", "a".repeat(36), "poi_highlight", 12_345, 56_789, 60_000,
        )
        val point = pointBody.getJSONArray("segments").getJSONObject(0)
        assertEquals("poi", point.getString("actionType"))
        assertEquals("poi_highlight", point.getString("category"))
        assertEquals(12.345, point.getJSONArray("segment").getDouble(0), 0.0)
        assertEquals(12.345, point.getJSONArray("segment").getDouble(1), 0.0)
    }

    @Test
    fun parsesSkipMutePointAndWholeVideoActionsForCurrentCid() {
        val parsed = client.parseSegments(
            """
                [{
                  "videoID": "BV1jumpscare",
                  "segments": [
                    {"segment":[0,1],"cid":"42","UUID":"skip-default","category":"sponsor"},
                    {"segment":[10,12],"cid":"42","UUID":"mute","category":"jumpscare","actionType":"mute"},
                    {"segment":[20],"cid":"42","UUID":"poi","category":"poi_highlight","actionType":"poi","votes":3},
                    {"segment":[21,25],"cid":"42","UUID":"poi-with-end","category":"poi_highlight","actionType":"poi"},
                    {"segment":[30,40],"cid":"42","UUID":"full","category":"exclusive_access","actionType":"full"},
                    {"segment":[40,45],"cid":"42","UUID":"chapter","category":"sponsor","actionType":"chapter"},
                    {"segment":[40,45],"cid":"99","UUID":"mute-wrong-cid","category":"sponsor","actionType":"mute"}
                  ]
                }]
            """.trimIndent(),
            bvid = "BV1jumpscare",
            cid = "42",
        )

        assertEquals(
            setOf("skip-default", "mute", "poi", "poi-with-end", "full"),
            parsed.map { it.uuid }.toSet(),
        )
        val byId = parsed.associateBy { it.uuid }
        assertEquals(SponsorBlockClient.ACTION_SKIP, byId.getValue("skip-default").actionType)
        assertEquals("jumpscare", byId.getValue("mute").category)
        assertEquals(SponsorBlockClient.ACTION_MUTE, byId.getValue("mute").actionType)
        assertEquals(10_000, byId.getValue("mute").startMs)
        assertEquals(12_000, byId.getValue("mute").endMs)

        val point = byId.getValue("poi")
        assertEquals(SponsorBlockClient.ACTION_POI, point.actionType)
        assertEquals("poi_highlight", point.category)
        assertEquals(20_000, point.startMs)
        assertEquals(20_000, point.endMs)
        assertEquals(3, point.votes)
        val pointWithEnd = byId.getValue("poi-with-end")
        assertEquals(21_000, pointWithEnd.startMs)
        assertEquals(21_000, pointWithEnd.endMs)

        val full = byId.getValue("full")
        assertEquals(SponsorBlockClient.ACTION_FULL, full.actionType)
        assertEquals("exclusive_access", full.category)
        assertEquals(0, full.startMs)
        assertEquals(0, full.endMs)
    }

    @Test
    fun muteTypeSegmentsAreGatedByMuteSettingWhileSkipSegmentsStayActive() {
        val segments = listOf(
            SponsorBlockClient.Segment(0, 5_000, "skip", "sponsor", actionType = SponsorBlockClient.ACTION_SKIP),
            SponsorBlockClient.Segment(10_000, 15_000, "mute", "jumpscare", actionType = SponsorBlockClient.ACTION_MUTE),
            SponsorBlockClient.Segment(20_000, 21_000, "short", "sponsor", actionType = SponsorBlockClient.ACTION_MUTE),
            SponsorBlockClient.Segment(30_000, 35_000, "unknown", "sponsor", actionType = "chapter"),
        )

        assertEquals(listOf("skip"), filterActiveSegments(segments, SettingsSnapshot(muteSegments = false)).map { it.uuid })
        assertEquals(listOf("skip", "mute", "short"), filterActiveSegments(segments, SettingsSnapshot(muteSegments = true)).map { it.uuid })
        assertEquals(
            listOf("skip", "short"),
            filterActiveSegments(
                segments,
                SettingsSnapshot(muteSegments = true, categoryModes = SettingsContract.DEFAULT_CATEGORY_MODES + ("jumpscare" to CategoryMode.DISABLED)),
            ).map { it.uuid },
        )
        assertEquals(
            listOf("skip", "mute"),
            filterActiveSegments(segments, SettingsSnapshot(muteSegments = true, minDurationSeconds = 2)).map { it.uuid },
        )
    }
}
