package uk.co.tsasystems.tvhub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import uk.co.tsasystems.tvhub.cameras.*
import uk.co.tsasystems.tvhub.ha.EntityState

class ReviewTest {
    private val door = Feed("camera.porch", "Porch", "frigate", "front_door")
    private val hall = Feed("camera.hall", "Hall", "frigate", "hall")
    private val plain = Feed("camera.kitchen", "Kitchen", null, null)
    private val window = Period(100, 1100)

    @Test fun discoverRenamedCamerasAndKeepLiveOnlyEntities() {
        val meta = JSONObject().put("client_id", "frigate").put("camera_name", "front_door").put("friendly_name", "Porch")
        val feeds = Review.feeds(listOf(
            EntityState("camera.kitchen", "idle", JSONObject().put("friendly_name", "Kitchen")),
            EntityState("camera.porch", "idle", meta), EntityState("light.porch", "on", meta)
        ), listOf("camera.porch"))
        assertEquals(listOf(door, plain), feeds)
        assertFalse(plain.hasHistory)
    }

    @Test fun queriesUseOneInstanceAndOnlySelectedCameras() {
        val cmd = Review.eventsCommand(listOf(door, hall), "person", window)
        assertEquals("frigate", cmd.getString("instance_id"))
        assertEquals("front_door", cmd.getJSONArray("cameras").getString(0))
        assertEquals("person", cmd.getJSONArray("labels").getString(0))
        assertEquals(100, cmd.getInt("after"))
        assertThrows(IllegalArgumentException::class.java) {
            Review.eventsCommand(listOf(door, hall.copy(instance="garage")), null, window)
        }
        assertThrows(IllegalArgumentException::class.java) { Review.recordingCommand(plain, window) }
    }

    @Test fun acceptTextAndArrayResultsButDropUnlistedCameraAndBadPaths() {
        val rows = """[
          {"id":"124-a","camera":"hall","label":"car","start_time":124.9,"end_time":130.1,"has_clip":1,"has_snapshot":true},
          {"id":"999-b","camera":"hall","start_time":999,"end_time":null,"has_clip":true},
          {"id":"123-z","camera":"unlisted","start_time":123},
          {"id":"../invalid","camera":"hall","start_time":132}
        ]"""
        val events = Review.events(rows, listOf(hall), 1000)
        assertEquals(events, Review.events(JSONArray(rows), listOf(hall), 1000))
        assertEquals(2, events.size)
        assertEquals(Period(994, 1000), events.first().clip)
        assertEquals(Period(119, 136), events.last().clip)
        assertEquals("/api/frigate/frigate/snapshot/124-a", events.last().image)
    }

    @Test fun handleSnapshotsWithoutClips() {
        val rows = """[{"id":"201.1-abc","camera":"hall","start_time":201,"has_clip":0,"has_snapshot":1}]"""
        val event = Review.events(rows, listOf(hall), 300).single()
        assertNull(event.clip)
        assertTrue(event.snapshot)
    }

    @Test fun mergeAdjacentSegmentsWithoutBridgingGapsOrCrossingHour() {
        val rows = """[{"start_time":200,"end_time":450},{"start_time":80,"end_time":200.1},
            {"start_time":500,"end_time":1250},{"start_time":750,"end_time":760},
            {"start_time":1200,"end_time":1300},{"start_time":430,"end_time":399},{}]"""
        assertEquals(listOf(Period(100,400),Period(400,450),Period(500,800),Period(800,1100)), Review.recordings(rows, window))
        assertTrue(Review.recordings("[]",window).isEmpty())
    }

    @Test fun boundProxyPathsAndDurations() {
        assertEquals("/api/frigate/frigate/recording/front_door/start/132/end/199", Review.video(door,Period(132,199)))
        assertThrows(IllegalArgumentException::class.java) { Review.video(door.copy(camera="../other"),Period(132,199)) }
        assertThrows(IllegalArgumentException::class.java) { Review.video(door,window) }
        assertThrows(IllegalArgumentException::class.java) { Review.recordingCommand(door,Period(1,4000)) }
    }

    @Test fun gridStartsAtSelectionAndNeverDuplicatesFeeds() {
        val feeds = listOf(door,hall,plain)
        assertEquals(listOf(plain,door), Review.grid(feeds,plain,2))
        assertEquals(listOf(hall,plain,door), Review.grid(feeds,hall,4))
        assertEquals(listOf(door), Review.grid(feeds,door,1))
    }
}
