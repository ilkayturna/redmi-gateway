import Foundation

// A standalone executable: no device, AVFoundation mocks, call, or recorded audio.
// Compile this file together with the production CallAudioTiming.swift.
@main
struct CallAudioTimingTests {
    static var failures = 0

    static func expect(_ condition: @autoclosure () -> Bool, _ message: String) {
        if !condition() { failures += 1; print("FAIL: \(message)") }
    }

    static func main() {
        captureBatchesArePaced()
        schedulerStallCatchesUpOnlyAboveTheReserve()
        microphoneReprimesAfterStarvation()
        transientEmptyQueueKeepsPacing()
        pacedSpeechHasNoSendGaps()
        reloadedReserveCannotBypassPacing()
        timerCadenceSurvivesHandlerCostAndWakeJitter()
        midIntervalStallCatchUpIsBounded()
        discardedReserveCannotReplaySpeech()
        mutedCaptureCannotReplayAfterUnmute()
        delayedCallbackCannotReplayMutedInterval()
        staleAndOverflowingCaptureIsDiscarded()
        staleCaptureCannotEnterRestartedStream()
        playbackMaintainsReserveAndReprimesAfterAGap()
        playbackAdaptsDownToLowLatencyFloorAndUpOnSpikes()
        oldPlaybackCompletionCannotDrainNewStream()
        playbackCapacityStaysBounded()
        redundantCopyIsUsedOnlyWhenItsOriginalWasLost()
        if failures != 0 { print("\(failures) audio timing regression(s)"); exit(1) }
        print("PASS: 18 call audio timing regressions")
    }

    // Break caught: emitting every frame from one tap callback at the same instant.
    static func captureBatchesArePaced() {
        for batchSize in [1, 5, 10] { // 20 / 100 / 200 ms microphone callbacks.
            var pacer = CallAudioPacer<Int>()
            var sent: [(Int, Double)] = []
            var sequence = 0
            for tick in 1...120 {
                let now = Double(tick) * 0.02
                if tick % batchSize == 0 {
                    let frames = Array(sequence..<(sequence + batchSize))
                    sequence += batchSize
                    pacer.enqueue(frames, capturedAt: now, now: now, generation: pacer.generation)
                }
                // Multiple callbacks at one deadline must not drain the whole batch.
                for _ in 0..<12 {
                    if let frame = pacer.next(now: now) { sent.append((frame, now)) }
                }
            }
            expect(sent.count >= 108, "\(batchSize)-frame capture maintains speech throughput")
            expect(sent.enumerated().allSatisfy { $0.offset == $0.element.0 },
                   "\(batchSize)-frame capture preserves PCM order without drops")
            expect(zip(sent, sent.dropFirst()).allSatisfy { $0.1.1 - $0.0.1 >= 0.019999 },
                   "\(batchSize)-frame capture emits at most one packet per 20 ms")
        }
    }

    // Break caught: restarting a full interval from actual time after a late wake. That sent one
    // frame less than the microphone produced on every late tick (48/s versus 50/s), and the
    // surplus slowly overflowed the queue. A deep backlog now catches up in bounded 5 ms steps;
    // one wake still emits at most one packet.
    static func schedulerStallCatchesUpOnlyAboveTheReserve() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue(Array(0..<10), capturedAt: 0.2, now: 0.2, generation: pacer.generation)
        expect(pacer.next(now: 0.2) == 0, "first paced frame")
        expect(pacer.next(now: 0.28) == 1, "delayed scheduler emits one fresh frame")
        expect(pacer.next(now: 0.28) == nil, "one wake never emits two packets")
        // Eight frames remain, which is the catch-up threshold: schedule the next slot 5 ms out.
        expect(pacer.nextWakeUp(now: 0.28) <= 0.2851, "deep backlog gets a bounded catch-up slot")
        expect(pacer.next(now: 0.284) == nil, "catch-up still waits its 5 ms slot")
        expect(pacer.next(now: 0.285) == 2, "catch-up sends the next frame in order")
        expect(pacer.next(now: 0.285) == nil, "catch-up never drains the queue in one wake")
    }

    // Break caught: restarting speech with a single frame after an empty queue. The queue has to be
    // empty for a real outage (seven frame periods), not merely between two microphone callbacks -
    // see transientEmptyQueueKeepsPacing for the healthy case that must not rebuild.
    static func microphoneReprimesAfterStarvation() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue([1, 2, 3], capturedAt: 0.04, now: 0.04, generation: pacer.generation)
        _ = pacer.next(now: 0.04); _ = pacer.next(now: 0.06); _ = pacer.next(now: 0.08)
        expect(pacer.next(now: 0.10) == nil, "empty microphone queue has no fabricated PCM")
        pacer.enqueue([4], capturedAt: 0.30, now: 0.30, generation: pacer.generation)
        expect(pacer.next(now: 0.30) == nil, "mic waits for reserve after starvation")
        pacer.enqueue([5], capturedAt: 0.32, now: 0.32, generation: pacer.generation)
        expect(pacer.next(now: 0.32) == nil, "two frames do not prematurely resume mic")
        pacer.enqueue([6], capturedAt: 0.34, now: 0.34, generation: pacer.generation)
        expect(pacer.next(now: 0.34) == 4, "mic resumes oldest fresh speech with reserve")
    }

    // Break caught (the 08:33 crackle): treating every empty queue as starvation. The tap produces
    // a frame every ~21 ms and the timer takes one every 20 ms, so a healthy queue is empty for a
    // moment all the time; rebuilding the three-frame reserve there sent clumps of frames with
    // 60-100 ms holes (measured on the Redmi: burst=5, gap=338 ms, 46.7 frames/s), which drained
    // its 20 ms buffer into concealment. Only an empty queue older than one timer period starves.
    static func transientEmptyQueueKeepsPacing() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue([1, 2, 3], capturedAt: 0.04, now: 0.04, generation: pacer.generation)
        _ = pacer.next(now: 0.04); _ = pacer.next(now: 0.06); _ = pacer.next(now: 0.08)
        expect(pacer.next(now: 0.10) == nil, "empty microphone queue has no fabricated PCM")
        pacer.enqueue([4], capturedAt: 0.10, now: 0.10, generation: pacer.generation)
        expect(pacer.next(now: 0.10) == 4, "a queue empty for one period keeps sending")
        pacer.enqueue([5], capturedAt: 0.12, now: 0.12, generation: pacer.generation)
        expect(pacer.next(now: 0.12) == 5, "steady speech keeps flowing without a new reserve")
        pacer.reset()
        pacer.enqueue([6], capturedAt: 0.30, now: 0.30, generation: pacer.generation)
        expect(pacer.next(now: 0.30) == nil, "a restarted stream builds its three-frame reserve")
        pacer.enqueue([7], capturedAt: 0.32, now: 0.32, generation: pacer.generation)
        expect(pacer.next(now: 0.32) == nil, "two frames are not yet a reserve")
        pacer.enqueue([8], capturedAt: 0.34, now: 0.34, generation: pacer.generation)
        expect(pacer.next(now: 0.34) == 6, "the new stream resumes with its reserve in order")
    }

    // Break caught: the same re-priming at the cadence the Redmi actually measured. The tap
    // delivered one frame every ~21 ms (46.7 frames/s in bursts) and the consumer takes one every
    // 20 ms, so the queue drains for real; rebuilding the reserve on each drain then turned the
    // small production shortfall into 60 ms holes (measured: gap=338 ms at the worst). The sender
    // may only be as fast as its microphone, but it must never add a hole of its own.
    static func pacedSpeechHasNoSendGaps() {
        var pacer = CallAudioPacer<Int>()
        var sent: [(Int, Double)] = []
        var captured = 0
        var captureAt = 0.021
        var wake = 0.021
        while wake < 10 {
            while captureAt <= wake + 0.000000001 {
                pacer.enqueue([captured], capturedAt: captureAt, now: wake, generation: pacer.generation)
                captured += 1
                captureAt += 0.021
            }
            if let frame = pacer.next(now: wake) { sent.append((frame, wake)) }
            wake = pacer.nextWakeUp(now: wake)
        }
        expect(sent.count >= 470, "the sender keeps up with the measured 47.6 frames per second")
        expect(sent.map { $0.0 } == Array(0..<sent.count), "steady capture keeps PCM order")
        let gaps = zip(sent, sent.dropFirst()).map { $0.1.1 - $0.0.1 }
        expect(gaps.allSatisfy { $0 <= 0.045 }, "the sender adds no hole beyond the capture period")
    }

    // Break caught: unbounded capture backlog and sending obsolete speech after a stall.
    static func staleAndOverflowingCaptureIsDiscarded() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue(Array(1...30), capturedAt: 0.4, now: 0.4, generation: pacer.generation)
        expect(pacer.next(now: 0.4) == 7, "overflow keeps the newest twenty-four fresh PCM frames")
        expect(pacer.next(now: 1.0) == nil, "expired speech cannot leave the sender")
        pacer.enqueue([31, 32, 33], capturedAt: 0.3, now: 1.0, generation: pacer.generation)
        expect(pacer.next(now: 1.0) == nil, "delayed capture work cannot revive stale speech")
    }

    // Break caught: draining a reserve clears the last send deadline, allowing
    // another newly captured reserve to emit a packet at the same instant.
    static func reloadedReserveCannotBypassPacing() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue([1, 2, 3], capturedAt: 0.04, now: 0.04, generation: pacer.generation)
        _ = pacer.next(now: 0.04); _ = pacer.next(now: 0.06)
        expect(pacer.next(now: 0.08) == 3, "old reserve finishes")
        pacer.enqueue([4, 5, 6], capturedAt: 0.08, now: 0.08, generation: pacer.generation)
        expect(pacer.next(now: 0.08) == nil, "fresh reserve cannot burst after a drain")
        expect(pacer.next(now: 0.099) == nil, "fresh reserve retains the complete interval")
        expect(pacer.next(now: 0.1) == 4, "fresh reserve resumes at its due time")
    }

    // Break caught: rearming now+20ms adds every tick's wake jitter and handler
    // cost to the producer's20ms sample period, filling the queue and dropping speech.
    static func timerCadenceSurvivesHandlerCostAndWakeJitter() {
        var pacer = CallAudioPacer<Int>()
        var captured = 0
        var captureAt = 0.02
        var wake = 0.02
        var sent: [(Int, Double)] = []
        let wakeDelays = [0.0005, 0.001, 0.0001, 0.0008]
        while wake < 30 {
            while captureAt <= wake + 0.000000001 {
                pacer.enqueue([captured], capturedAt: captureAt, now: wake, generation: pacer.generation)
                captured += 1
                captureAt = Double(captured + 1) * 0.02
            }
            if let frame = pacer.next(now: wake) { sent.append((frame, wake)) }
            expect(pacer.next(now: wake) == nil, "jittered wake never emits a second packet")
            // 0.5ms encryption/handler work, then at most1ms timer wake delay.
            wake = pacer.nextWakeUp(now: wake + 0.0005) + wakeDelays[sent.count % wakeDelays.count]
        }
        expect(sent.count >= 1470, "30-second capture sustains at least49 PCM frames per second")
        expect(sent.enumerated().allSatisfy { $0.offset == $0.element.0 },
               "normal timer jitter never overflows or expires ordered speech")
        expect(zip(sent, sent.dropFirst()).allSatisfy { $0.1.1 - $0.0.1 >= 0.018 },
               "ordinary timer jitter preserves bounded packet separation")
    }

    // Break caught: preserving a nominal deadline after a 19 ms late wake used to emit the next
    // packet 1 ms later. The catch-up path is now explicit and bounded: one packet per 5 ms slot,
    // and only while more than 160 ms of speech is queued.
    static func midIntervalStallCatchUpIsBounded() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue(Array(0..<10), capturedAt: 0.2, now: 0.2, generation: pacer.generation)
        _ = pacer.next(now: 0.2)
        expect(pacer.next(now: 0.239) == 1, "late wake emits one frame")
        expect(pacer.nextWakeUp(now: 0.2395) >= 0.244, "late wake schedules one catch-up slot")
        expect(pacer.next(now: 0.2439) == nil, "missed phase cannot emit immediately")
        expect(pacer.next(now: 0.244) == 2, "missed phase resumes one catch-up packet later")
    }

    // Break caught: mute toggles retain the paced reserve and replay old speech.
    static func discardedReserveCannotReplaySpeech() {
        var pacer = CallAudioPacer<Int>()
        pacer.enqueue([1, 2, 3], capturedAt: 0.1, now: 0.1, generation: pacer.generation)
        _ = pacer.next(now: 0.1)
        let generation = pacer.generation
        pacer.discardPending()
        expect(pacer.next(now: 0.12) == nil, "discarded reserve contains no retained speech")
        expect(pacer.generation == generation, "mute discard keeps the live tap generation")
        pacer.enqueue([4, 5, 6], capturedAt: 0.14, now: 0.14, generation: generation)
        expect(pacer.next(now: 0.14) == 4, "mute discard accepts a fresh reserve")
    }

    // Break caught: captured muted speech is held as real PCM and escapes on unmute,
    // or a tap callback started before a mute toggle enqueues afterwards.
    static func mutedCaptureCannotReplayAfterUnmute() {
        var control = CallAudioCaptureMute()
        let speech: [[Int16]] = [[123, -456, 789]]
        let silence: [[Int16]] = [[0, 0, 0]]
        let old = control.generation
        _ = control.setMuted(true, now: 0.1)
        let muted = control.generation
        expect(control.filter(speech, capturedAt: 0.14, capturedGeneration: muted, capturedWhileMuted: true) == silence,
               "muted microphone PCM becomes silence before buffering")
        _ = control.setMuted(false, now: 0.2)
        expect(control.filter(speech, capturedAt: 0.14, capturedGeneration: muted, capturedWhileMuted: true) == silence,
               "unmute cannot replay captured private speech")
        expect(control.filter(speech, capturedAt: 0.1, capturedGeneration: old, capturedWhileMuted: false) == silence,
               "late tap crossing a mute transition cannot revive old speech")
        expect(control.filter(speech, capturedAt: 0.24, capturedGeneration: control.generation, capturedWhileMuted: false) == speech,
               "fresh unmuted capture retains real speech")
    }

    // Break caught: a200ms hardware callback delivered after unmute has the new
    // control snapshot but contains PCM that the device captured while muted.
    static func delayedCallbackCannotReplayMutedInterval() {
        var control = CallAudioCaptureMute()
        _ = control.setMuted(true, now: 0.1)
        _ = control.setMuted(false, now: 0.2)
        let delayed: [[Int16]] = Array(repeating: [123, -456], count: 10)
        expect(control.filter(delayed, capturedAt: 0.21, capturedGeneration: control.generation,
                              capturedWhileMuted: false) == Array(repeating: [0, 0], count: 10),
               "late200ms callback cannot replay any frame captured during mute")
        expect(control.filter([[1], [2], [3]], capturedAt: 0.25,
                              capturedGeneration: control.generation, capturedWhileMuted: false) == [[0], [2], [3]],
               "only capture safely after unmute may contain real speech")
    }

    // Break caught: an old input tap closure appending PCM after stop/start.
    static func staleCaptureCannotEnterRestartedStream() {
        var pacer = CallAudioPacer<Int>()
        let old = pacer.generation
        pacer.enqueue([1, 2, 3], capturedAt: 0.1, now: 0.1, generation: old)
        pacer.reset()
        pacer.enqueue([4, 5, 6], capturedAt: 0.2, now: 0.2, generation: old)
        expect(pacer.next(now: 0.2) == nil, "restart clears queued and late old capture")
        pacer.enqueue([7, 8, 9], capturedAt: 0.3, now: 0.3, generation: pacer.generation)
        expect(pacer.next(now: 0.3) == 7, "new stream accepts its own capture")
    }

    // Break caught: scheduling every arriving frame immediately or failing to expand on gaps.
    // The player starts on a 200 ms opening reserve (10 frames), absorbs moderate gaps without
    // underrun, and expands to cover a deeper outage on re-prime.
    static func playbackMaintainsReserveAndReprimesAfterAGap() {
        var playback = CallAudioPlaybackBuffer<Int>()
        for frame in 1...9 {
            expect(playback.enqueue(frame, now: Double(frame - 1) * 0.02).isEmpty,
                   "downlink keeps building the opening jitter reserve")
        }
        expect(playback.enqueue(10, now: 0.18) == Array(1...10),
               "downlink starts with the 200 ms opening reserve")
        let generation = playback.generation

        // A 140 ms arrival gap consumes seven buffers but leaves three: the player stays ahead
        // and the next frame refills without silence.
        for _ in 0..<7 { expect(playback.completed(generation: generation) == nil,
                                "the reserve is not refilled without an arrival") }
        expect(playback.scheduledFrames == 3, "140 ms gap leaves the player ahead")
        expect(playback.enqueue(11, now: 0.32) == [11],
               "the next arrival refills the maintained reserve")
        expect(playback.underruns == 0, "a 140 ms gap does not underrun")
        expect(playback.maxArrivalGapMs >= 140, "the arrival gap is visible in diagnostics")

        // A real outage drains the player. The re-prime reserve covers the 400 ms gap that caused
        // it, so the same outage cannot repeat immediately.
        for _ in 0..<4 { playback.completed(generation: generation) }
        expect(playback.scheduledFrames == 0, "the outage drained the player")
        expect(playback.enqueue(12, now: 0.72).isEmpty,
               "a 400 ms gap re-primes instead of playing one frame into a dry player")
        expect(playback.underruns == 1, "the real underrun is visible in diagnostics")
        for frame in 13...32 {
            expect(playback.enqueue(frame, now: 0.72 + Double(frame - 12) * 0.02).isEmpty,
                   "re-prime waits for the reserve the gap proved necessary")
        }
        expect(playback.enqueue(33, now: 0.72 + Double(33 - 12) * 0.02) == Array(12...33),
               "downlink resumes in order with the deeper 440 ms reserve")
        expect(playback.enqueue(34, now: 0.72 + Double(34 - 12) * 0.02).isEmpty,
               "a full reserve does not schedule beyond its target")
        expect(playback.completed(generation: generation) == 34,
               "one completion releases exactly one queued frame")
    }

    // Break caught: keeping a fixed 400 ms reserve forever on a clean link (adding ~280 ms of
    // unnecessary conversation lag) or keeping a spike's 300+ ms reserve after the link recovers.
    static func playbackAdaptsDownToLowLatencyFloorAndUpOnSpikes() {
        var playback = CallAudioPlaybackBuffer<Int>()
        for frame in 1...10 {
            _ = playback.enqueue(frame, now: Double(frame - 1) * 0.02)
        }
        expect(playback.scheduledFrames == 10, "starts at 200 ms opening reserve")
        let gen = playback.generation
        var now = 0.20
        var next = 11
        for _ in 0..<300 { // 6 seconds of clean 20 ms arrivals
            playback.completed(generation: gen)
            _ = playback.enqueue(next, now: now)
            next += 1
            now += 0.02
        }
        expect(playback.targetFrames == 6, "clean link decays target to 120 ms floor")
        expect(playback.scheduledFrames == 6, "clean link sheds excess player latency to 120 ms")
        expect(playback.underruns == 0, "latency decay causes zero underruns")

        // Drain and inject a 250 ms spike -> fast attack to 15 frames (300 ms).
        for _ in 0..<7 { playback.completed(generation: gen) }
        expect(playback.scheduledFrames == 0, "player drained before spike")
        now += 0.23 // total 0.25 s since last arrival (12.5 frames -> ceil 13 + 2 = 15)
        _ = playback.enqueue(next, now: now)
        next += 1
        expect(playback.targetFrames == 15, "250 ms spike raises target immediately to 300 ms")
        for _ in 0..<14 {
            now += 0.02
            _ = playback.enqueue(next, now: now)
            next += 1
        }
        expect(playback.scheduledFrames == 15, "spike reserve is respected")

        // 15 seconds of clean traffic -> decays back to 120 ms floor.
        for _ in 0..<750 {
            now += 0.02
            playback.completed(generation: gen)
            _ = playback.enqueue(next, now: now)
            next += 1
        }
        expect(playback.targetFrames == 6, "target decays back to 120 ms after 10 s clean window")
        expect(playback.scheduledFrames == 6, "scheduled frames return to 120 ms floor")
    }

    // Break caught: an AVAudioPlayerNode completion from before stop mutating a new stream.
    static func oldPlaybackCompletionCannotDrainNewStream() {
        var playback = CallAudioPlaybackBuffer<Int>()
        let old = playback.generation
        for frame in 1...9 { _ = playback.enqueue(frame, now: Double(frame - 1) * 0.02) }
        playback.reset()
        for frame in 4...12 {
            expect(playback.enqueue(frame, now: 0.1 + Double(frame - 4) * 0.02).isEmpty,
                   "new playback builds its reserve")
        }
        expect(playback.enqueue(13, now: 0.28) == Array(4...13), "new playback starts")
        expect(playback.enqueue(14, now: 0.30) == [], "new playback keeps its reserve")
        for _ in 0..<10 { playback.completed(generation: old) }
        expect(playback.scheduledFrames == 10, "old completions leave new playback untouched")
        expect(playback.enqueue(15, now: 0.32) == [],
               "old completions cannot force false rebuffer")
        expect(playback.completed(generation: playback.generation) == 14,
               "the new stream still releases its queued speech in order")
    }

    // Break caught: scheduling an unbounded amount of stale playback into AVAudioPlayerNode.
    static func playbackCapacityStaysBounded() {
        var playback = CallAudioPlaybackBuffer<Int>()
        var scheduled: [Int] = []
        for frame in 1...30 { scheduled += playback.enqueue(frame, now: 0) }
        expect(scheduled == Array(1...10), "the player is fed only up to its reserve")
        expect(playback.droppedFrames == 2, "downlink overflow is observable in counters")
        expect(playback.scheduledFrames == 10, "scheduled audio stays at the reserve target")
    }

    // Break caught: replaying the redundant copy even when its original arrived (an audible 20 ms
    // repeat), or ignoring the copy when the previous packet was lost (a 20 ms hole the copy was
    // meant to remove). The measured downlink loses about 2.5% of packets; the copy heals one loss.
    static func redundantCopyIsUsedOnlyWhenItsOriginalWasLost() {
        expect(!RedundantFramePolicy.copyIsNew(counter: 1, lastPcmCounter: 0),
               "the first plain packet has no copy")
        expect(!RedundantFramePolicy.copyIsNew(counter: 6, lastPcmCounter: 5),
               "an arrived previous frame is not replayed")
        expect(RedundantFramePolicy.copyIsNew(counter: 7, lastPcmCounter: 5),
               "a missing previous packet makes the copy new")
        expect(RedundantFramePolicy.copyIsNew(counter: 2, lastPcmCounter: 0),
               "a lost first packet is rebuilt from the next copy")
        expect(!RedundantFramePolicy.copyIsNew(counter: 1, lastPcmCounter: 1),
               "a same-counter copy is never new")
    }
}
