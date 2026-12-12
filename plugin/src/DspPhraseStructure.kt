package automix

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Beat-synchronous music structure segmentation and REPET-SIM vocal foreground refinement.
 *
 * Combines multi-scale Gaussian checkerboard novelty (1, 4, and 8 bar radii -> 2, 8, and 16 bar windows)
 * with diagonal-smoothed recurrence-to-lag structural novelty (Serra et al., 2014), and reuses the same
 * non-local beat recurrence matrix to separate repeating harmonic accompaniment from foreground vocals.
 */
internal object DspPhraseStructure {
    private const val EMBED_STEPS = 3
    private const val SAME_BAR_EXCLUSION = 4
    private const val VOCAL_MIN_SEPARATION = 8
    private const val VOCAL_NEIGHBORS = 7
    private const val DIAGONAL_FILTER_LEN = 7
    private const val LAG_HALF_WINDOW = 8
    private const val UNBEATED_SPLIT_SECONDS = 1.85

    data class Result(
        val localBoundaries: FloatArray,
        val phraseBoundaries: FloatArray,
        val drops: FloatArray,
        val refinedVoice: FloatArray
    )

    fun analyze(
        times: DoubleArray,
        frames: FloatArray,
        vocalSubbands: FloatArray,
        vocalBandCount: Int,
        syllabicModulation: FloatArray,
        percussiveBurst: FloatArray,
        profile: DspProfile,
        audibleStart: Double,
        audibleEnd: Double
    ): Result {
        val count = times.size
        val localBoundaries = FloatArray(count)
        val phraseBoundaries = FloatArray(count)
        val drops = FloatArray(count)
        val refinedVoice = FloatArray(count) { i ->
            frames[i * DspMixFeatures.WIDTH + DspMixFeatures.VOICE]
        }
        if (count == 0) return Result(localBoundaries, phraseBoundaries, drops, refinedVoice)

        computeFallbackLocalNovelty(times, frames, localBoundaries, drops)
        localBoundaries.copyInto(phraseBoundaries)

        // Run multi-scale musical bar analysis strictly on contiguous real-beat runs so synthetic
        // 0.5 s gap anchors in unbeated intros/outros are never mistaken for musical beats.
        val beatIndices = locateRealBeats(times, profile.beats)
        val runs = splitContiguousBeatRuns(times, beatIndices)
        val hasDownbeats = profile.downbeats.isNotEmpty()
        val isDownbeat = BooleanArray(count) { idx ->
            hasDownbeats && matchesTime(profile.downbeats, times[idx], tolerance = 0.035)
        }

        for (run in runs) {
            if (run.size < 8) continue
            checkDspInterrupted()
            analyzeBeatRun(
                run = run,
                times = times,
                frames = frames,
                vocalSubbands = vocalSubbands,
                vocalBandCount = vocalBandCount,
                syllabicModulation = syllabicModulation,
                percussiveBurst = percussiveBurst,
                hasDownbeats = hasDownbeats,
                isDownbeat = isDownbeat,
                localOut = localBoundaries,
                phraseOut = phraseBoundaries,
                dropsOut = drops,
                voiceOut = refinedVoice
            )
        }

        // Mark physical musical openings and endings so clean 4/8-bar DJ intros at beat 0 remain eligible.
        applyEdgePhraseAnchors(times, beatIndices, isDownbeat, hasDownbeats, audibleStart, audibleEnd, phraseBoundaries)
        return Result(localBoundaries, phraseBoundaries, drops, refinedVoice)
    }

    private fun analyzeBeatRun(
        run: IntArray,
        times: DoubleArray,
        frames: FloatArray,
        vocalSubbands: FloatArray,
        vocalBandCount: Int,
        syllabicModulation: FloatArray,
        percussiveBurst: FloatArray,
        hasDownbeats: Boolean,
        isDownbeat: BooleanArray,
        localOut: FloatArray,
        phraseOut: FloatArray,
        dropsOut: FloatArray,
        voiceOut: FloatArray
    ) {
        val n = run.size
        val similarity = buildEmbeddedSimilarityMatrix(run, frames)

        val foote1Bar = footeCheckerboardNovelty(similarity, n, radius = 4)
        val foote4Bar = if (n >= 16) footeCheckerboardNovelty(similarity, n, radius = 16) else FloatArray(n)
        val foote8Bar = if (n >= 32) footeCheckerboardNovelty(similarity, n, radius = 32) else FloatArray(n)
        val lagNovelty = if (n >= 20) recurrenceLagNovelty(similarity, n) else FloatArray(n)

        normalizePeak(foote1Bar)
        normalizePeak(foote4Bar)
        normalizePeak(foote8Bar)
        normalizePeak(lagNovelty)

        for (k in 0 until n) {
            val gridIdx = run[k]
            val local = foote1Bar[k]
            localOut[gridIdx] = max(localOut[gridIdx] * 0.45f, local).coerceIn(0f, 1f)

            var macroSum = 0.20 * local
            var weightSum = 0.20
            if (n >= 16 && k >= 8 && n - k >= 8) {
                macroSum += 0.40 * foote4Bar[k]
                weightSum += 0.40
            }
            if (n >= 32 && k >= 16 && n - k >= 16) {
                macroSum += 0.25 * foote8Bar[k]
                weightSum += 0.25
            }
            if (n >= 20 && k >= LAG_HALF_WINDOW && n - k >= LAG_HALF_WINDOW) {
                macroSum += 0.15 * lagNovelty[k]
                weightSum += 0.15
            }
            val macro = macroSum / weightSum
            // Coarse-to-fine sharpening anchors wide 4/8-bar peaks onto the exact bar transient.
            val anchor = 0.42 + 0.58 * local
            val meterWeight = when {
                !hasDownbeats -> 1.0
                isDownbeat[gridIdx] -> 1.14
                else -> 0.84
            }
            phraseOut[gridIdx] = (macro * anchor * meterWeight).coerceIn(0.0, 1.0).toFloat()

            // Multi-bar drop detection compares up to 4 bars (16 beats) before and after the boundary.
            val span = min(16, min(k, n - k))
            if (span >= 4) {
                var levelBefore = 0.0
                var levelAfter = 0.0
                var lowImpactBefore = 0.0
                var lowImpactAfter = 0.0
                for (offset in 0 until span) {
                    val leftIdx = run[k - span + offset]
                    val rightIdx = run[k + offset]
                    val leftBase = leftIdx * DspMixFeatures.WIDTH
                    val rightBase = rightIdx * DspMixFeatures.WIDTH
                    levelBefore += frames[leftBase + DspMixFeatures.LEVEL]
                    levelAfter += frames[rightBase + DspMixFeatures.LEVEL]
                    lowImpactBefore += 0.55 * frames[leftBase + DspMixFeatures.BASS] + 0.45 * percussiveBurst[leftIdx]
                    lowImpactAfter += 0.55 * frames[rightBase + DspMixFeatures.BASS] + 0.45 * percussiveBurst[rightIdx]
                }
                val levelJump = (levelAfter - levelBefore) / span
                val impactJump = (lowImpactAfter - lowImpactBefore) / span
                val lift = ((levelJump - 0.14) * 2.1 + max(0.0, impactJump - 0.06) * 1.4).coerceIn(0.0, 1.0)
                dropsOut[gridIdx] = (lift * max(phraseOut[gridIdx].toDouble(), local.toDouble() * 0.85))
                    .coerceIn(0.0, 1.0).toFloat()
            }
        }

        if (vocalBandCount > 0 && n >= VOCAL_MIN_SEPARATION * 2) {
            refineVocalForeground(
                run = run,
                similarity = similarity,
                frames = frames,
                vocalSubbands = vocalSubbands,
                vocalBandCount = vocalBandCount,
                syllabicModulation = syllabicModulation,
                voiceOut = voiceOut
            )
        } else {
            for (gridIdx in run) {
                val baseVoice = voiceOut[gridIdx].toDouble()
                val modFactor = 0.68 + 0.32 * syllabicModulation[gridIdx].coerceIn(0f, 1f)
                voiceOut[gridIdx] = (baseVoice * modFactor).coerceIn(0.0, 1.0).toFloat()
            }
        }
    }

    /**
     * Time-delay embedded cosine similarity matrix across beat-synchronous timbre, chroma, and level.
     */
    private fun buildEmbeddedSimilarityMatrix(run: IntArray, frames: FloatArray): FloatArray {
        val n = run.size
        val singleDim = DspMixFeatures.LEVEL + 1
        val embeddedDim = singleDim * EMBED_STEPS
        val vectors = FloatArray(n * embeddedDim)
        for (k in 0 until n) {
            val outOffset = k * embeddedDim
            var normSq = 0.0
            for (step in 0 until EMBED_STEPS) {
                val srcBeat = run[(k + step - EMBED_STEPS / 2).coerceIn(0, n - 1)]
                val srcBase = srcBeat * DspMixFeatures.WIDTH
                val stepOffset = outOffset + step * singleDim
                for (f in 0 until DspMixFeatures.BANDS) {
                    val timbre = frames[srcBase + f]
                    val chroma = frames[srcBase + DspMixFeatures.CHROMA + f] * 1.15f
                    vectors[stepOffset + f] = timbre
                    vectors[stepOffset + DspMixFeatures.CHROMA + f] = chroma
                    normSq += timbre * timbre + chroma * chroma
                }
                val level = frames[srcBase + DspMixFeatures.LEVEL] * 0.65f
                vectors[stepOffset + DspMixFeatures.LEVEL] = level
                normSq += level * level
            }
            val invNorm = (1.0 / sqrt(normSq.coerceAtLeast(1e-12))).toFloat()
            for (d in 0 until embeddedDim) vectors[outOffset + d] *= invNorm
        }

        val matrix = FloatArray(n * n)
        for (i in 0 until n) {
            matrix[i * n + i] = 1f
            val baseI = i * embeddedDim
            for (j in i + 1 until n) {
                val baseJ = j * embeddedDim
                var dot = 0f
                for (d in 0 until embeddedDim) dot += vectors[baseI + d] * vectors[baseJ + d]
                val sim = dot.coerceIn(0f, 1f)
                matrix[i * n + j] = sim
                matrix[j * n + i] = sim
            }
        }
        return matrix
    }

    private fun footeCheckerboardNovelty(similarity: FloatArray, n: Int, radius: Int): FloatArray {
        val novelty = FloatArray(n)
        val sigma = radius * 0.5
        val taper = DoubleArray(radius + 1) { m -> exp(-(m * m) / (2.0 * sigma * sigma)) }
        val minSide = max(4, radius / 2)
        for (center in minSide..(n - minSide)) {
            val r = min(radius, min(center, n - center))
            var contrast = 0.0
            var totalWeight = 0.0
            for (m in 1..r) {
                val wm = taper[m]
                val leftRow = (center - m) * n
                val rightRow = (center + m - 1) * n
                for (p in 1..r) {
                    val w = wm * taper[p]
                    val withinPast = similarity[leftRow + (center - p)]
                    val withinFuture = similarity[rightRow + (center + p - 1)]
                    val across = similarity[leftRow + (center + p - 1)]
                    contrast += w * (withinPast + withinFuture - 2.0 * across)
                    totalWeight += w
                }
            }
            if (totalWeight > 1e-9) {
                novelty[center] = max(0.0, contrast / (2.0 * totalWeight)).toFloat()
            }
        }
        return novelty
    }

    /**
     * Converts a k-NN affinity recurrence matrix into diagonal-filtered time-lag coordinates
     * (`lag[l, t] = R_f[(t + l) % n, t]`) and measures structural repetition changes across bars.
     */
    private fun recurrenceLagNovelty(similarity: FloatArray, n: Int): FloatArray {
        val neighbors = (2 * ceil(sqrt((n - 2 * SAME_BAR_EXCLUSION + 1).coerceAtLeast(1).toDouble())).toInt())
            .coerceIn(4, 24)
        val affinity = FloatArray(n * n)
        val rowScores = FloatArray(n)
        for (i in 0 until n) {
            var count = 0
            for (j in 0 until n) {
                if (abs(i - j) >= SAME_BAR_EXCLUSION) rowScores[count++] = similarity[i * n + j]
            }
            if (count == 0) continue
            val threshold = kthLargest(rowScores, count, min(neighbors, count))
            if (threshold <= 0f) continue
            for (j in 0 until n) {
                if (abs(i - j) >= SAME_BAR_EXCLUSION) {
                    val s = similarity[i * n + j]
                    if (s >= threshold) {
                        if (s > affinity[i * n + j]) affinity[i * n + j] = s
                        if (s > affinity[j * n + i]) affinity[j * n + i] = s
                    }
                }
            }
        }

        // Smooth diagonals to retain sustained multi-beat repetitions and transform to lag matrix.
        val halfDiag = DIAGONAL_FILTER_LEN / 2
        val lagMatrix = FloatArray(n * n)
        for (t in 0 until n) {
            for (lag in SAME_BAR_EXCLUSION until n - SAME_BAR_EXCLUSION) {
                var sum = 0f
                var valid = 0
                for (d in -halfDiag..halfDiag) {
                    val col = t + d
                    if (col !in 0 until n) continue
                    val row = (col + lag) % n
                    sum += affinity[row * n + col]
                    valid++
                }
                if (valid > 0) lagMatrix[t * n + lag] = sum / valid
            }
        }

        val novelty = FloatArray(n)
        val leftMean = DoubleArray(n)
        val rightMean = DoubleArray(n)
        for (center in LAG_HALF_WINDOW..(n - LAG_HALF_WINDOW)) {
            leftMean.fill(0.0)
            rightMean.fill(0.0)
            for (offset in 0 until LAG_HALF_WINDOW) {
                val leftBase = (center - LAG_HALF_WINDOW + offset) * n
                val rightBase = (center + offset) * n
                for (lag in SAME_BAR_EXCLUSION until n - SAME_BAR_EXCLUSION) {
                    leftMean[lag] += lagMatrix[leftBase + lag]
                    rightMean[lag] += lagMatrix[rightBase + lag]
                }
            }
            var diffSq = 0.0
            var leftNorm = 0.0
            var rightNorm = 0.0
            for (lag in SAME_BAR_EXCLUSION until n - SAME_BAR_EXCLUSION) {
                val a = leftMean[lag] / LAG_HALF_WINDOW
                val b = rightMean[lag] / LAG_HALF_WINDOW
                val d = b - a
                diffSq += d * d
                leftNorm += a * a
                rightNorm += b * b
            }
            val denom = sqrt(leftNorm) + sqrt(rightNorm) + 1e-6
            novelty[center] = (sqrt(diffSq) / denom).toFloat()
        }
        return novelty
    }

    /**
     * REPET-SIM (Rafii & Pardo; `librosa.decompose.nn_filter` with median aggregation):
     * finds distant bars (`|i - j| >= 8` beats) sharing the same harmonic chroma and bass/high backing,
     * estimates repeating chord/riff accompaniment via median filtering, and isolates modulated lead vocals.
     */
    private fun refineVocalForeground(
        run: IntArray,
        similarity: FloatArray,
        frames: FloatArray,
        vocalSubbands: FloatArray,
        vocalBandCount: Int,
        syllabicModulation: FloatArray,
        voiceOut: FloatArray
    ) {
        val n = run.size
        val backingSimilarity = buildBackingSimilarityMatrix(run, frames, similarity)
        val topIndices = IntArray(VOCAL_NEIGHBORS)
        val topScores = FloatArray(VOCAL_NEIGHBORS)
        val scratch = FloatArray(VOCAL_NEIGHBORS)

        for (i in 0 until n) {
            topScores.fill(-1f)
            var found = 0
            for (j in 0 until n) {
                if (abs(i - j) < VOCAL_MIN_SEPARATION) continue
                val sim = backingSimilarity[i * n + j]
                if (sim < 0.56f) continue
                var slot = if (found < VOCAL_NEIGHBORS) found++ else VOCAL_NEIGHBORS - 1
                if (sim <= topScores[slot]) continue
                while (slot > 0 && sim > topScores[slot - 1]) {
                    topScores[slot] = topScores[slot - 1]
                    topIndices[slot] = topIndices[slot - 1]
                    slot--
                }
                topScores[slot] = sim
                topIndices[slot] = j
            }

            val gridIdx = run[i]
            val rawVoice = voiceOut[gridIdx].toDouble()
            val mod = syllabicModulation[gridIdx].coerceIn(0f, 1f).toDouble()
            if (found < 3) {
                voiceOut[gridIdx] = (rawVoice * (0.65 + 0.35 * mod)).coerceIn(0.0, 1.0).toFloat()
                continue
            }

            var meanSim = 0.0
            for (m in 0 until found) meanSim += topScores[m]
            meanSim /= found
            val repetitionConfidence = ((meanSim - 0.56) / 0.26).coerceIn(0.0, 0.92)

            val selfBandOffset = gridIdx * vocalBandCount
            var totalHarmMid = 0.0
            var foregroundMid = 0.0
            for (b in 0 until vocalBandCount) {
                val value = vocalSubbands[selfBandOffset + b].toDouble()
                totalHarmMid += value
                for (m in 0 until found) {
                    val neighborGridIdx = run[topIndices[m]]
                    scratch[m] = vocalSubbands[neighborGridIdx * vocalBandCount + b]
                }
                val background = medianInPlace(scratch, found).toDouble() * repetitionConfidence
                val residual = max(0.0, value - background)
                val fgSq = residual * residual
                val bgSq = background * background
                val softMask = fgSq / (fgSq + bgSq + 1e-12)
                foregroundMid += value * softMask
            }
            val foregroundRatio = if (totalHarmMid > 1e-9) (foregroundMid / totalHarmMid).coerceIn(0.0, 1.0) else 0.0
            // Modulated vocal formants (3-8 Hz syllables/vibrato) resist suppression compared to static chord beds.
            val retention = (foregroundRatio * (0.75 + 0.45 * mod) + 0.14 * mod).coerceIn(0.08, 1.15)
            voiceOut[gridIdx] = (rawVoice * retention).coerceIn(0.0, 1.0).toFloat()
        }
    }

    private fun buildBackingSimilarityMatrix(run: IntArray, frames: FloatArray, fullSimilarity: FloatArray): FloatArray {
        val n = run.size
        val dim = DspMixFeatures.BANDS + 6 // 12 chroma + 4 low bands (<240 Hz) + 2 high bands (>3800 Hz)
        val vectors = FloatArray(n * dim)
        for (k in 0 until n) {
            val base = run[k] * DspMixFeatures.WIDTH
            val out = k * dim
            var normSq = 0.0
            for (c in 0 until DspMixFeatures.BANDS) {
                val v = frames[base + DspMixFeatures.CHROMA + c] * 1.25f
                vectors[out + c] = v
                normSq += v * v
            }
            val outerBands = intArrayOf(0, 1, 2, 3, 10, 11)
            for ((idx, band) in outerBands.withIndex()) {
                val v = frames[base + band] * 0.75f
                vectors[out + DspMixFeatures.BANDS + idx] = v
                normSq += v * v
            }
            val inv = (1.0 / sqrt(normSq.coerceAtLeast(1e-12))).toFloat()
            for (d in 0 until dim) vectors[out + d] *= inv
        }
        val matrix = FloatArray(n * n)
        for (i in 0 until n) {
            matrix[i * n + i] = 1f
            val bi = i * dim
            for (j in i + 1 until n) {
                val bj = j * dim
                var dot = 0f
                for (d in 0 until dim) dot += vectors[bi + d] * vectors[bj + d]
                val combined = (0.72f * dot.coerceIn(0f, 1f) + 0.28f * fullSimilarity[i * n + j]).coerceIn(0f, 1f)
                matrix[i * n + j] = combined
                matrix[j * n + i] = combined
            }
        }
        return matrix
    }

    private fun computeFallbackLocalNovelty(
        times: DoubleArray,
        frames: FloatArray,
        boundaries: FloatArray,
        drops: FloatArray
    ) {
        val half = 4
        if (times.size < half * 2) return
        val left = DoubleArray(DspMixFeatures.VOICE)
        val right = DoubleArray(left.size)
        for (i in half..times.size - half) {
            left.fill(0.0)
            right.fill(0.0)
            for (j in 0 until half) {
                val leftBase = (i - half + j) * DspMixFeatures.WIDTH
                val rightBase = (i + j) * DspMixFeatures.WIDTH
                for (f in left.indices) {
                    left[f] += frames[leftBase + f] / half
                    right[f] += frames[rightBase + f] / half
                }
            }
            val departure = abs(right[DspMixFeatures.LEVEL] - left[DspMixFeatures.LEVEL])
            var spectral = 0.0
            for (f in 0 until DspMixFeatures.LEVEL) {
                val diff = right[f] - left[f]
                spectral += diff * diff
            }
            boundaries[i] = (0.6 * sqrt(spectral) + 0.65 * departure).coerceIn(0.0, 1.0).toFloat()
            drops[i] = ((right[DspMixFeatures.LEVEL] - left[DspMixFeatures.LEVEL] - 0.22) * 2.0)
                .coerceIn(0.0, 1.0).toFloat() * boundaries[i]
        }
    }

    private fun applyEdgePhraseAnchors(
        times: DoubleArray,
        beatIndices: IntArray,
        isDownbeat: BooleanArray,
        hasDownbeats: Boolean,
        audibleStart: Double,
        audibleEnd: Double,
        phraseBoundaries: FloatArray
    ) {
        if (beatIndices.isEmpty()) return
        val openingIdx = beatIndices.firstOrNull { idx ->
            times[idx] >= audibleStart - 0.15 && (!hasDownbeats || isDownbeat[idx])
        } ?: beatIndices.firstOrNull { times[it] >= audibleStart - 0.15 }
        if (openingIdx != null && times[openingIdx] <= audibleStart + 3.0) {
            phraseBoundaries[openingIdx] = max(phraseBoundaries[openingIdx], 0.68f)
        }
        val closingIdx = beatIndices.lastOrNull { idx ->
            times[idx] <= audibleEnd + 0.15 && (!hasDownbeats || isDownbeat[idx])
        } ?: beatIndices.lastOrNull { times[it] <= audibleEnd + 0.15 }
        if (closingIdx != null && times[closingIdx] >= audibleEnd - 3.0) {
            phraseBoundaries[closingIdx] = max(phraseBoundaries[closingIdx], 0.62f)
        }
    }

    private fun locateRealBeats(times: DoubleArray, beats: DoubleArray): IntArray {
        if (beats.isEmpty() || times.isEmpty()) return IntArray(0)
        val indices = ArrayList<Int>(beats.size)
        var cursor = 0
        for (beat in beats) {
            while (cursor + 1 < times.size && times[cursor] < beat - 1e-3) cursor++
            val candidate = when {
                abs(times[cursor] - beat) <= 2e-3 -> cursor
                cursor > 0 && abs(times[cursor - 1] - beat) <= 2e-3 -> cursor - 1
                else -> -1
            }
            if (candidate >= 0 && (indices.isEmpty() || indices.last() != candidate)) {
                indices += candidate
            }
        }
        return indices.toIntArray()
    }

    private fun splitContiguousBeatRuns(times: DoubleArray, beatIndices: IntArray): List<IntArray> {
        if (beatIndices.isEmpty()) return emptyList()
        val runs = ArrayList<IntArray>()
        var start = 0
        for (i in 1..beatIndices.size) {
            val split = i == beatIndices.size ||
                beatIndices[i] != beatIndices[i - 1] + 1 ||
                times[beatIndices[i]] - times[beatIndices[i - 1]] > UNBEATED_SPLIT_SECONDS
            if (split) {
                runs += beatIndices.copyOfRange(start, i)
                start = i
            }
        }
        return runs
    }

    private fun matchesTime(sortedTimes: DoubleArray, target: Double, tolerance: Double): Boolean {
        val pos = sortedTimes.binarySearch(target)
        if (pos >= 0) return true
        val insert = -pos - 1
        if (insert < sortedTimes.size && abs(sortedTimes[insert] - target) <= tolerance) return true
        if (insert > 0 && abs(sortedTimes[insert - 1] - target) <= tolerance) return true
        return false
    }

    private fun normalizePeak(values: FloatArray) {
        var maxVal = 0f
        for (v in values) if (v > maxVal) maxVal = v
        if (maxVal <= 1e-6f) return
        val scale = 1f / maxVal
        for (i in values.indices) values[i] = (values[i] * scale).coerceIn(0f, 1f)
    }

    private fun kthLargest(buffer: FloatArray, length: Int, k: Int): Float {
        // Small buffer (n <= ~1000): partial insertion/selection without allocating.
        val copy = buffer.copyOf(length)
        copy.sort()
        return copy[(length - k).coerceIn(0, length - 1)]
    }

    private fun medianInPlace(values: FloatArray, length: Int): Float {
        for (i in 1 until length) {
            val current = values[i]
            var j = i - 1
            while (j >= 0 && values[j] > current) {
                values[j + 1] = values[j]
                j--
            }
            values[j + 1] = current
        }
        val mid = length / 2
        return if (length % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) * 0.5f
    }
}
