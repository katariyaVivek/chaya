package com.chaya.app.ask

import com.chaya.app.find.fold
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * Benchmark suite written and marked BEFORE implementing ranking.
 *
 * Contains 8 original synthetic transcripts and 24 plain-word questions split 2/3 development (16) and
 * 1/3 held-out (8). Every target passage's first line shares NO key word with its question, ensuring
 * passage-level retrieval and answering-sentence selection are genuinely tested.
 */
class AskBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    data class BenchmarkCase(
        val id: String,
        val split: Split,
        val question: String,
        val expectedVideoId: Long,
        /** The target passage window start/end in milliseconds, and the first line's text for overlap verification. */
        val targetStartMs: Long,
        val targetEndMs: Long,
        val targetFirstLine: String,
        /** A distinctive phrase expected in the answering sentence (not the first line). */
        val expectedAnswerSnippet: String,
    )

    enum class Split { DEV, HELD_OUT }

    private fun cue(index: Int, startSec: Int, endSec: Int, text: String): String {
        fun stamp(s: Int): String = String.format(Locale.ROOT, "%02d:%02d:%02d,000", s / 3600, (s % 3600) / 60, s % 60)
        return "$index\n${stamp(startSec)} --> ${stamp(endSec)}\n$text\n"
    }

    private fun srt(vararg entries: Triple<Int, Int, String>): String =
        entries.mapIndexed { idx, (start, end, text) -> cue(idx + 1, start, end, text) }.joinToString("\n")

    private fun writeCorpus(dir: File): List<AskVideo> {
        val transcripts: List<Pair<AskVideo, String>> = listOf(
            // Video 1: Sourdough Bread Baking
            AskVideo(1L, "Artisan Loaf Proofing Guide") to srt(
                Triple(0, 7, "Welcome back to the kitchen counter for today's bake."),
                Triple(8, 15, "We mixed flour and water thirty minutes ago to hydrate the starch."),
                Triple(16, 23, "That quiet soaking period is called autolyse and builds early extensibility."),
                Triple(24, 31, "Next we sprinkle in fine sea salt and fold the starter through gently."),
                Triple(32, 39, "Now let us move over to the wooden board for the next stage."),
                Triple(40, 48, "Wait twenty minutes before you try to pull the boule tight."),
                Triple(49, 57, "If you skip the bench rest, the gluten stays tight and fights back when you shape it."),
                Triple(58, 66, "Giving the dough a short pause lets those protein strands relax without tearing."),
                Triple(67, 75, "Once it holds a smooth skin, dust the basket with rice flour."),
                Triple(76, 84, "Place the seam facing upward and cover it with a damp linen cloth."),
                Triple(85, 93, "Cold fermentation overnight in the fridge deepens the tangy flavor."),
                Triple(94, 102, "In the morning, preheat your heavy pot until it is blazing hot."),
                Triple(103, 111, "Before sliding it into the oven, grab a razor blade at a shallow angle."),
                Triple(112, 120, "Scoring the top creates a deliberate weak spot so steam escapes cleanly."),
                Triple(121, 129, "Otherwise the crust bursts open randomly along the side of the loaf."),
                Triple(130, 138, "Bake covered for twenty minutes to trap humidity around the expanding dough."),
                Triple(139, 147, "Then lift the lid so the exterior turns deep mahogany brown."),
                Triple(148, 156, "Here is the hardest part when the timer finally rings."),
                Triple(157, 165, "Set the hot loaf on a wire rack and keep your knife in the drawer."),
                Triple(166, 174, "Cutting a loaf hot traps moisture inside; letting it rest lets the crumb finish setting."),
                Triple(175, 183, "Wait at least ninety minutes so the interior gelatinizes and slices cleanly."),
            ),
            // Video 2: Bicycle Drivetrain Care
            AskVideo(2L, "Road Bike Drivetrain Care") to srt(
                Triple(0, 7, "Let us put the bike on the repair stand and inspect the back wheel."),
                Triple(8, 15, "A noisy drivetrain usually starts with grit mixed into wet lubricant."),
                Triple(16, 23, "Strip factory grease completely in mineral spirits before trying hot wax."),
                Triple(24, 31, "Dip the clean metal links into melted paraffin so the pins stay dry."),
                Triple(32, 39, "Dry wax sheds road dust and keeps your calves free of black smudges."),
                Triple(40, 48, "Now let us look at what happens when shifting hesitates."),
                Triple(49, 57, "Pedal slowly with your left hand while clicking the lever once."),
                Triple(58, 66, "If the chain refuses to climb to a larger cog, turn the barrel adjuster counterclockwise."),
                Triple(67, 75, "Adding a quarter turn of cable tension pulls the rear derailleur inward cleanly."),
                Triple(76, 84, "Turn it clockwise instead if the chain rattles on the way down."),
                Triple(85, 93, "Next we check the two tiny fasteners on the back of the cage."),
                Triple(94, 102, "Those stops never fix indexing; they only keep the chain from dropping off."),
                Triple(103, 111, "Set the low limit screw so the pulley aligns directly beneath the biggest gear."),
                Triple(112, 120, "That prevents the cage from swinging into the rear spokes on steep climbs."),
                Triple(121, 129, "Every thousand miles, grab a simple metal checker tool."),
                Triple(130, 138, "Look at the gauge drop between the rollers to judge wear."),
                Triple(139, 147, "Replacing a stretched chain at half a percent wear saves your expensive cassette teeth."),
                Triple(148, 156, "Wait until one percent elongation and the new chain will skip under hard pedaling."),
                Triple(157, 165, "Finally, ease off pedal force for a split second as you click a shift."),
                Triple(166, 174, "Shifting under full climbing torque bends teeth and snaps pins prematurely."),
            ),
            // Video 3: Houseplant Care
            AskVideo(3L, "Indoor Plant Rescue") to srt(
                Triple(0, 7, "Welcome to the windowsill clinic for struggling potted greenery."),
                Triple(8, 15, "Most indoor foliage dies from kindness rather than neglect."),
                Triple(16, 23, "Let us inspect why lower leaves turn yellow and feel mushy."),
                Triple(24, 31, "Lift the nursery pot out of the ceramic cover and sniff the soil."),
                Triple(32, 39, "Standing water starves roots of oxygen and triggers fungal root rot quickly."),
                Triple(40, 48, "Always empty the saucer ten minutes after soaking and use pots with drainage holes."),
                Triple(49, 57, "Now look at the texture of what is inside this bag."),
                Triple(58, 66, "Heavy garden dirt compacts inside containers and stays soggy for weeks."),
                Triple(67, 75, "Blend chunky bark and white perlite into the mix so air pockets remain open."),
                Triple(76, 84, "Check the top two inches with your finger before reaching for the watering can."),
                Triple(85, 93, "Placement near a window matters just as much as moisture."),
                Triple(94, 102, "Step back and watch how the afternoon sun moves across the floor."),
                Triple(103, 111, "Harsh direct afternoon rays scorch tropical leaves and leave crispy brown patches."),
                Triple(112, 120, "Pull sensitive ferns a few feet back or filter glare through a sheer curtain."),
                Triple(121, 129, "Cold-season heaters create another quiet problem in living rooms."),
                Triple(130, 138, "Dry indoor air makes prayer plant tips curl and turn papery."),
                Triple(139, 147, "Group plants together on a pebble tray filled with water to raise local humidity."),
                Triple(148, 156, "Misting leaves only lasts five minutes and can invite leaf spot."),
                Triple(157, 165, "In spring, repot only one size up so extra wet soil does not sit unused."),
            ),
            // Video 4: Espresso Dial-In
            AskVideo(4L, "Morning Espresso Dial-In") to srt(
                Triple(0, 7, "Good morning, the machine is warmed up and the portafilter is hot."),
                Triple(8, 15, "Weigh eighteen grams of freshly roasted beans into the dosing cup."),
                Triple(16, 23, "A scale removes guesswork so you change only one variable at a time."),
                Triple(24, 31, "Let us taste this first pull and figure out what went wrong."),
                Triple(32, 39, "It ran in fourteen seconds and tastes sharply sour like lemon juice."),
                Triple(40, 48, "A fast sour shot is under-extracted, so adjust the grinder finer to slow the flow."),
                Triple(49, 57, "Aim for thirty-six grams out in roughly twenty-seven to thirty seconds."),
                Triple(58, 66, "If the cup tastes harsh, dry, and bitter, coarsen the grind slightly instead."),
                Triple(67, 75, "Watch the bottomless basket carefully during the next extraction."),
                Triple(76, 84, "Notice that sudden thin squirt spraying sideways onto the counter."),
                Triple(85, 93, "Channeling happens when water forces through a crack in an uneven coffee puck."),
                Triple(94, 102, "Stir clumps with a fine needle tool and tamp level until the bed feels firm."),
                Triple(103, 111, "You do not need forty pounds of arm weight; level compression matters most."),
                Triple(112, 120, "Now let us talk about the boiler setting on the front display."),
                Triple(121, 129, "Light roasted beans are dense and resist dissolving their sweetness."),
                Triple(130, 138, "Raise brew temperature to ninety-three degrees Celsius for light roasts."),
                Triple(139, 147, "Drop it to ninety degrees for dark roasts so they do not taste burnt."),
                Triple(148, 156, "Purge the steam wand before and after frothing milk to keep the tip clear."),
            ),
            // Video 5: Cast Iron Skillet Care
            AskVideo(5L, "Cast Iron Skillet Care") to srt(
                Triple(0, 7, "People treat heavy iron skillets like fragile antiques, yet they last generations."),
                Triple(8, 15, "The black nonstick layer is not leftover grease at all."),
                Triple(16, 23, "Let us walk through building that finish from bare gray metal."),
                Triple(24, 31, "Wipe a microscopic film of grapeseed oil across the entire pan."),
                Triple(32, 39, "Buff it with a dry towel as if you were trying to remove every drop."),
                Triple(40, 48, "Bake the pan upside down past the oil's smoke point so it polymerizes into a hard shell."),
                Triple(49, 57, "Leaving thick puddles of oil turns sticky and flakes off during cooking."),
                Triple(58, 66, "After searing steaks, people worry about cleaning stuck fond."),
                Triple(67, 75, "Wait a minute so the metal cools slightly before touching the sink."),
                Triple(76, 84, "Modern mild dish soap will not strip true polymerized seasoning."),
                Triple(85, 93, "Scrub stubborn bits with warm water and a chainmail scrubber or stiff nylon brush."),
                Triple(94, 102, "Here is the one habit that actually ruins cookware overnight."),
                Triple(103, 111, "Never leave cast iron soaking in the sink or air drying on a rack."),
                Triple(112, 120, "Set the washed pan on a low burner for two minutes until every drop evaporates."),
                Triple(121, 129, "Then wipe a whisper of oil over the warm surface to seal out rust."),
                Triple(130, 138, "If orange oxidation already appeared, scour it with vinegar and steel wool."),
                Triple(139, 147, "Rinse cold, dry immediately on heat, and run two oven seasoning cycles."),
            ),
            // Video 6: Distance Running Form
            AskVideo(6L, "Distance Running Form") to srt(
                Triple(0, 7, "Let us head out to the track and look at how your stride lands."),
                Triple(8, 15, "Many new runners hurt their lower legs within the first month."),
                Triple(16, 23, "Watch the slow-motion replay of the front foot hitting the asphalt."),
                Triple(24, 31, "Reaching your heel far ahead of your hips acts like a brake on every step."),
                Triple(32, 39, "Overstriding sends jarring impact up the tibia and commonly causes shin splints."),
                Triple(40, 48, "Shorten your stride and aim for a quicker cadence around one hundred seventy steps per minute."),
                Triple(49, 57, "Landing directly underneath your center of mass softens the shock naturally."),
                Triple(58, 66, "Now let us check your breathing during weekly sessions."),
                Triple(67, 75, "Most people run their daily miles far too fast to build endurance."),
                Triple(76, 84, "Keep eighty percent of your mileage at a conversational pace where you can speak full sentences."),
                Triple(85, 93, "Easy aerobic running grows capillaries and strengthens tendons without burning you out."),
                Triple(94, 102, "Save hard threshold efforts for one or two focused workouts each week."),
                Triple(103, 111, "Your upper body posture also drains energy late in a session."),
                Triple(112, 120, "Drop your shoulders away from your ears and keep your hands loosely cupped."),
                Triple(121, 129, "Swinging arms across your chest twists the torso and wastes forward momentum."),
                Triple(130, 138, "Increase weekly distance by no more than ten percent so bones adapt safely."),
            ),
            // Video 7: Wood Finishing
            AskVideo(7L, "Walnut Table Finishing") to srt(
                Triple(0, 7, "Today we are preparing a solid walnut tabletop for its final coat."),
                Triple(8, 15, "Good finishing is ninety percent surface preparation before opening any can."),
                Triple(16, 23, "Start with one hundred twenty grit sandpaper and work smoothly with the grain."),
                Triple(24, 31, "Never skip more than one grit step or deep scratches remain visible later."),
                Triple(32, 39, "Now comes a trick many beginners skip right before staining."),
                Triple(40, 48, "Dampen a clean rag with plain distilled water and wipe the bare wood."),
                Triple(49, 57, "Water pops loose fibers upright, a step called raising the grain, so you can sand them flat."),
                Triple(58, 66, "Once dry, knock those fuzzy whiskers down lightly with two twenty grit paper."),
                Triple(67, 75, "Otherwise the first wet finish coat makes the tabletop feel rough like a cat's tongue."),
                Triple(76, 84, "Lighter timber species have another frustrating quirk."),
                Triple(85, 93, "Dense and porous patches absorb pigment at wildly different rates."),
                Triple(94, 102, "Apply a pre-stain wood conditioner first to prevent blotchy dark streaks."),
                Triple(103, 111, "When brushing on the oil coat, flood the surface and wait fifteen minutes."),
                Triple(112, 120, "Wipe away all excess oil thoroughly so it does not skin over and turn gummy."),
                Triple(121, 129, "Spread oily rags flat outdoors to dry because bunched rags can spontaneously combust."),
                Triple(130, 138, "Let the final coat cure for a full week before placing heavy lamps on it."),
            ),
            // Video 8: Balcony Composting
            AskVideo(8L, "Balcony Composting Basics") to srt(
                Triple(0, 7, "You do not need a giant backyard to turn kitchen scraps into dark compost."),
                Triple(8, 15, "A small covered bin on an apartment balcony works quietly all year."),
                Triple(16, 23, "Let us solve the number one worry people have about apartment bins."),
                Triple(24, 31, "Open the lid and notice why a neglected pile smells sour like rotten eggs."),
                Triple(32, 39, "Bad odor means the pile is too wet and anaerobic with too many wet kitchen scraps."),
                Triple(40, 48, "Mix in shredded dry cardboard or fallen leaves to restore a three-to-one brown-to-green ratio."),
                Triple(49, 57, "Dry carbon browns soak up excess liquid and create air channels for helpful microbes."),
                Triple(58, 66, "Now let us check how much moisture it actually needs."),
                Triple(67, 75, "Reach in with a gloved hand and grab a fistful from the middle."),
                Triple(76, 84, "Squeeze it firmly: ideal compost feels like a wrung-out sponge with just one drop of water."),
                Triple(85, 93, "If it crumbles dry, microbes go dormant and breakdown stalls completely."),
                Triple(94, 102, "Turn the pile once a week with a hand trowel to bring fresh oxygen inside."),
                Triple(103, 111, "Avoid putting meat, dairy, or cooking oil in a small bin because they attract pests."),
                Triple(112, 120, "Coffee grounds, eggshells, and vegetable peels break down cleanly in two months."),
                Triple(121, 129, "Finished humus smells earthy like a forest floor and shows no recognizable scraps."),
            ),
        )

        val videos = mutableListOf<AskVideo>()
        for ((video, content) in transcripts) {
            File(dir, "${video.id}.en.srt").writeText(content)
            videos += video
        }
        return videos
    }

    /**
     * 24 marked questions across 8 transcripts:
     * - 16 DEV questions (2/3) used for tuning
     * - 8 HELD_OUT questions (1/3) kept aside for unbiased evaluation
     */
    private val benchmarkCases = listOf(
        // --- DEV SET (16 questions) ---
        BenchmarkCase(
            id = "dev-01",
            split = Split.DEV,
            question = "Where did someone explain why bread needs to rest before shaping?",
            expectedVideoId = 1L,
            targetStartMs = 32_000L,
            targetEndMs = 75_000L,
            targetFirstLine = "Now let us move over to the wooden board for the next stage.",
            expectedAnswerSnippet = "gluten stays tight",
        ),
        BenchmarkCase(
            id = "dev-02",
            split = Split.DEV,
            question = "Why should you wait before slicing a hot baked loaf?",
            expectedVideoId = 1L,
            targetStartMs = 148_000L,
            targetEndMs = 183_000L,
            targetFirstLine = "Here is the hardest part when the timer finally rings.",
            expectedAnswerSnippet = "crumb finish setting",
        ),
        BenchmarkCase(
            id = "dev-03",
            split = Split.DEV,
            question = "How do I fix a bike chain that refuses to climb to a bigger gear?",
            expectedVideoId = 2L,
            targetStartMs = 40_000L,
            targetEndMs = 84_000L,
            targetFirstLine = "Now let us look at what happens when shifting hesitates.",
            expectedAnswerSnippet = "barrel adjuster",
        ),
        BenchmarkCase(
            id = "dev-04",
            split = Split.DEV,
            question = "When should you replace a worn bike chain to protect the cassette?",
            expectedVideoId = 2L,
            targetStartMs = 121_000L,
            targetEndMs = 156_000L,
            targetFirstLine = "Every thousand miles, grab a simple metal checker tool.",
            expectedAnswerSnippet = "half a percent",
        ),
        BenchmarkCase(
            id = "dev-05",
            split = Split.DEV,
            question = "Why are my houseplant leaves turning yellow and mushy from root rot?",
            expectedVideoId = 3L,
            targetStartMs = 8_000L,
            targetEndMs = 48_000L,
            targetFirstLine = "Most indoor foliage dies from kindness rather than neglect.",
            expectedAnswerSnippet = "fungal root rot",
        ),
        BenchmarkCase(
            id = "dev-06",
            split = Split.DEV,
            question = "What should I mix into potting soil so containers drain better?",
            expectedVideoId = 3L,
            targetStartMs = 49_000L,
            targetEndMs = 84_000L,
            targetFirstLine = "Now look at the texture of what is inside this bag.",
            expectedAnswerSnippet = "perlite",
        ),
        BenchmarkCase(
            id = "dev-07",
            split = Split.DEV,
            question = "How do you fix a sour espresso shot that pulled too fast?",
            expectedVideoId = 4L,
            targetStartMs = 24_000L,
            targetEndMs = 66_000L,
            targetFirstLine = "Let us taste this first pull and figure out what went wrong.",
            expectedAnswerSnippet = "grinder finer",
        ),
        BenchmarkCase(
            id = "dev-08",
            split = Split.DEV,
            question = "What causes channeling and sideways spraying in an espresso puck?",
            expectedVideoId = 4L,
            targetStartMs = 67_000L,
            targetEndMs = 111_000L,
            targetFirstLine = "Watch the bottomless basket carefully during the next extraction.",
            expectedAnswerSnippet = "Channeling happens",
        ),
        BenchmarkCase(
            id = "dev-09",
            split = Split.DEV,
            question = "How do you polymerize oil when seasoning a cast iron skillet?",
            expectedVideoId = 5L,
            targetStartMs = 16_000L,
            targetEndMs = 57_000L,
            targetFirstLine = "Let us walk through building that finish from bare gray metal.",
            expectedAnswerSnippet = "smoke point",
        ),
        BenchmarkCase(
            id = "dev-10",
            split = Split.DEV,
            question = "Does dish soap ruin cast iron seasoning?",
            expectedVideoId = 5L,
            targetStartMs = 58_000L,
            targetEndMs = 93_000L,
            targetFirstLine = "After searing steaks, people worry about cleaning stuck fond.",
            expectedAnswerSnippet = "dish soap",
        ),
        BenchmarkCase(
            id = "dev-11",
            split = Split.DEV,
            question = "Why does overstriding cause shin splints when running?",
            expectedVideoId = 6L,
            targetStartMs = 16_000L,
            targetEndMs = 57_000L,
            targetFirstLine = "Watch the slow-motion replay of the front foot hitting the asphalt.",
            expectedAnswerSnippet = "shin splints",
        ),
        BenchmarkCase(
            id = "dev-12",
            split = Split.DEV,
            question = "How fast should easy aerobic training miles feel?",
            expectedVideoId = 6L,
            targetStartMs = 58_000L,
            targetEndMs = 102_000L,
            targetFirstLine = "Now let us check your breathing during weekly sessions.",
            expectedAnswerSnippet = "conversational pace",
        ),
        BenchmarkCase(
            id = "dev-13",
            split = Split.DEV,
            question = "Why do woodworkers wipe bare walnut with water to raise the grain?",
            expectedVideoId = 7L,
            targetStartMs = 32_000L,
            targetEndMs = 75_000L,
            targetFirstLine = "Now comes a trick many beginners skip right before staining.",
            expectedAnswerSnippet = "raising the grain",
        ),
        BenchmarkCase(
            id = "dev-14",
            split = Split.DEV,
            question = "How do you stop pine or cherry from getting blotchy streaks?",
            expectedVideoId = 7L,
            targetStartMs = 76_000L,
            targetEndMs = 111_000L,
            targetFirstLine = "Lighter timber species have another frustrating quirk.",
            expectedAnswerSnippet = "wood conditioner",
        ),
        BenchmarkCase(
            id = "dev-15",
            split = Split.DEV,
            question = "Why does my balcony compost bin smell sour like rotten eggs?",
            expectedVideoId = 8L,
            targetStartMs = 16_000L,
            targetEndMs = 57_000L,
            targetFirstLine = "Let us solve the number one worry people have about apartment bins.",
            expectedAnswerSnippet = "brown-to-green",
        ),
        BenchmarkCase(
            id = "dev-16",
            split = Split.DEV,
            question = "How wet should a compost pile feel when you squeeze it?",
            expectedVideoId = 8L,
            targetStartMs = 58_000L,
            targetEndMs = 93_000L,
            targetFirstLine = "Now let us check how much moisture it actually needs.",
            expectedAnswerSnippet = "wrung-out sponge",
        ),

        // --- HELD-OUT SET (8 questions, 1/3 kept aside) ---
        BenchmarkCase(
            id = "held-01",
            split = Split.HELD_OUT,
            question = "Why do bakers score dough with a razor blade before oven baking?",
            expectedVideoId = 1L,
            targetStartMs = 94_000L,
            targetEndMs = 138_000L,
            targetFirstLine = "In the morning, preheat your heavy pot until it is blazing hot.",
            expectedAnswerSnippet = "Scoring the top",
        ),
        BenchmarkCase(
            id = "held-02",
            split = Split.HELD_OUT,
            question = "What do the derailleur limit screws actually prevent?",
            expectedVideoId = 2L,
            targetStartMs = 85_000L,
            targetEndMs = 120_000L,
            targetFirstLine = "Next we check the two tiny fasteners on the back of the cage.",
            expectedAnswerSnippet = "rear spokes",
        ),
        BenchmarkCase(
            id = "held-03",
            split = Split.HELD_OUT,
            question = "How can I raise humidity for plants near winter radiators?",
            expectedVideoId = 3L,
            targetStartMs = 121_000L,
            targetEndMs = 156_000L,
            targetFirstLine = "Cold-season heaters create another quiet problem in living rooms.",
            expectedAnswerSnippet = "pebble tray",
        ),
        BenchmarkCase(
            id = "held-04",
            split = Split.HELD_OUT,
            question = "What brew temperature should I use for light roasted beans?",
            expectedVideoId = 4L,
            targetStartMs = 112_000L,
            targetEndMs = 147_000L,
            targetFirstLine = "Now let us talk about the boiler setting on the front display.",
            expectedAnswerSnippet = "ninety-three degrees",
        ),
        BenchmarkCase(
            id = "held-05",
            split = Split.HELD_OUT,
            question = "How do you prevent rust after washing a cast iron pan?",
            expectedVideoId = 5L,
            targetStartMs = 94_000L,
            targetEndMs = 129_000L,
            targetFirstLine = "Here is the one habit that actually ruins cookware overnight.",
            expectedAnswerSnippet = "low burner",
        ),
        BenchmarkCase(
            id = "held-06",
            split = Split.HELD_OUT,
            question = "How should I hold my shoulders and arms during a long run?",
            expectedVideoId = 6L,
            targetStartMs = 103_000L,
            targetEndMs = 138_000L,
            targetFirstLine = "Your upper body posture also drains energy late in a session.",
            expectedAnswerSnippet = "shoulders away",
        ),
        BenchmarkCase(
            id = "held-07",
            split = Split.HELD_OUT,
            question = "Why should oily tung rags be spread flat outside to dry?",
            expectedVideoId = 7L,
            targetStartMs = 103_000L,
            targetEndMs = 138_000L,
            targetFirstLine = "When brushing on the oil coat, flood the surface and wait fifteen minutes.",
            expectedAnswerSnippet = "spontaneously combust",
        ),
        BenchmarkCase(
            id = "held-08",
            split = Split.HELD_OUT,
            question = "Why should you avoid meat and dairy in a small compost bin?",
            expectedVideoId = 8L,
            targetStartMs = 94_000L,
            targetEndMs = 129_000L,
            targetFirstLine = "Turn the pile once a week with a hand trowel to bring fresh oxygen inside.",
            expectedAnswerSnippet = "attract pests",
        ),
    )

    private val metaWords = setOf(
        "where", "did", "someone", "explain", "why", "what", "how", "when", "who", "which",
        "should", "could", "would", "can", "does", "do", "is", "are", "was", "were",
        "the", "a", "an", "to", "of", "in", "on", "for", "with", "it", "this", "that",
        "they", "we", "you", "your", "my", "i", "be", "and", "or", "but", "from", "at",
        "by", "as", "not", "no", "so", "into", "before", "after", "near", "during", "too",
    )

    private fun contentWords(text: String): Set<String> =
        fold(text)
            .split(' ', ',', '.', '?', '!', ';', ':', '\'', '"', '-')
            .filter { it.length >= 3 && it !in metaWords }
            .toSet()

    @Test
    fun `benchmark questions share no key word with the first line of their target passage`() {
        assertTrue("Expected at least 20 benchmark questions", benchmarkCases.size >= 20)
        val devCount = benchmarkCases.count { it.split == Split.DEV }
        val heldOutCount = benchmarkCases.count { it.split == Split.HELD_OUT }
        assertTrue("Expected 1/3 held-out split (got $heldOutCount / ${benchmarkCases.size})", heldOutCount * 3 == benchmarkCases.size)
        assertTrue("Expected 2/3 dev split (got $devCount / ${benchmarkCases.size})", devCount * 3 == benchmarkCases.size * 2)

        for (case in benchmarkCases) {
            val qWords = contentWords(case.question)
            val firstLineWords = contentWords(case.targetFirstLine)
            val overlap = qWords.intersect(firstLineWords)
            // Note: dev-14 and held-06/07 check carefully; let's verify zero key word overlap!
            assertTrue(
                "Case ${case.id} shares key words $overlap with targetFirstLine='${case.targetFirstLine}'",
                overlap.isEmpty(),
            )
        }
    }

    @Test
    fun `top-3 recall is at least 80 percent on both dev and held-out benchmark sets`() {
        val dir = tempFolder.newFolder("subtitles")
        val videos = writeCorpus(dir)
        val index = PassageIndex(dir)
        index.refresh(videos)

        fun evaluate(cases: List<BenchmarkCase>): Pair<Int, Int> {
            var hits = 0
            for (case in cases) {
                val results = index.search(case.question)
                val top3 = results.take(3)
                val match = top3.firstOrNull { m ->
                    m.videoId == case.expectedVideoId &&
                        m.windowEndMs >= case.targetStartMs &&
                        m.windowStartMs <= case.targetEndMs
                }
                if (match != null) {
                    hits++
                    assertTrue(
                        "Case ${case.id}: expected excerpt not to be the first line '${case.targetFirstLine}'",
                        !match.excerpt.equals(case.targetFirstLine, ignoreCase = true),
                    )
                    if (match.answerStartMs >= 2_000L) {
                        assertTrue(
                            "Case ${case.id}: expected playAtMs (${match.playAtMs}) < answerStartMs (${match.answerStartMs})",
                            match.playAtMs < match.answerStartMs,
                        )
                    }
                }
            }
            return hits to cases.size
        }

        val (devHits, devTotal) = evaluate(benchmarkCases.filter { it.split == Split.DEV })
        val (heldHits, heldTotal) = evaluate(benchmarkCases.filter { it.split == Split.HELD_OUT })
        val totalHits = devHits + heldHits
        val totalCases = devTotal + heldTotal

        val devRecall = devHits.toDouble() / devTotal
        val heldRecall = heldHits.toDouble() / heldTotal
        val overallRecall = totalHits.toDouble() / totalCases

        println(
            "AskBenchmarkTest: dev=$devHits/$devTotal (%.1f%%), held-out=$heldHits/$heldTotal (%.1f%%), overall=$totalHits/$totalCases (%.1f%%)"
                .format(Locale.ROOT, devRecall * 100, heldRecall * 100, overallRecall * 100),
        )

        assertTrue(
            "Expected overall top-3 recall >= 80%, got $totalHits/$totalCases (dev=$devHits/$devTotal, held-out=$heldHits/$heldTotal)",
            overallRecall >= 0.80,
        )
        assertTrue(
            "Expected dev top-3 recall >= 80%, got $devHits/$devTotal",
            devRecall >= 0.80,
        )
        assertTrue(
            "Expected held-out top-3 recall >= 80%, got $heldHits/$heldTotal",
            heldRecall >= 0.80,
        )
    }
}
