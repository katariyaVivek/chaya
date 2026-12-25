# Finding things: how search forgives, and why this way

Every search box over a person's own things follows one set of rules: the Library, what is said in saved videos, and on
the phone history, bookmarks, open tabs and the address bar's suggestions. The rules live in
[`desktop/core/src/find.rs`](../desktop/core/src/find.rs) and its copy for the phone,
[`find/Find.kt`](../app/src/main/java/com/chaya/app/find/Find.kt). Both are held to the same cases,
[`find.json`](../desktop/core/tests/fixtures/find.json): change a rule there first.

## The rules

1. **As typed first.** Every word, in any order, each anywhere in the name ("train portugal" finds *Portugal by train*).
   Case, accents and lettering do not count ("ecole" finds *École*, "full" finds *𝗙𝘂𝗹𝗹*), nor does what splits a word
   ("spiderman" finds *Spider-Man*). A file name counts as well as a title, a page's address as well as its name.
2. **Misspellings only when nothing holds the words as typed.** Then only the nearest are kept, and the app says so:
   *No exact match. These are the closest.* (Suggestions under the address bar are offers already, and carry no note.) A search that finds something never has guesses mixed into it.
3. **How much is forgiven follows the word's length.** A slip is a letter wrong, missing, added, or swapped with the next.

   | Letters | Slips | Against |
   |---|---|---|
   | 1 to 3 | none | |
   | 4 | one | a whole word |
   | 5 to 7 | one | a whole word, or the start of one (it may still be being typed) |
   | 8 or more | two | the same |

   A wrong first letter counts as two slips, being rare.
4. **Never guessed at:** numbers ("2024" is not "2023"), scripts written without spaces (Chinese, Japanese, Thai: one
   character off is another word), and addresses, typed or listed. The name of a page's site may be misspelt.
5. **Order stays the list's own** (newest first). Suggestions put bookmarks first, then pages with a word beginning with
   what was typed, then those visited most and latest.

Only what the view shows is searched: in the grid, which holds what is saved, a download still running does not count as
the match that keeps the nearest saved one from being offered.

A list says when it is guessing on its own: titles may be a guess while the subtitle lines are not. The lines
are guessed at only when no title holds the words as typed, so a title spelt right is not followed by lines that are not.

## What it was chosen from

Measured on 3,516 real titles in many languages (from yt-dlp's own site tests), misspelt with slips in the proportions
people make them, and with codespell's list of about 65,000 misspellings people have really made. Each cell is how often
the title meant is among what is kept, in a library of 200. The last column is a word that is in *no* title, and how often
something is shown anyway: there, less is better.

| | Spelt right | A slip, 5+ letters | A slip, 4 letters | Real misspellings | Half typed, a slip | Not there, shown anyway |
|---|---|---|---|---|---|---|
| Before: the whole phrase, as typed | 51% | 4% | 7% | 1% | 4% | 0% |
| nucleo, set up as Helix does | 97% | 39% | 49% | 38% | 42% | **62%** |
| Every word, as typed | 99% | 7% | 12% | 2% | 8% | 0% |
| **Chaya now** | **100%** | **98%** | **80%** | **90%** | **92%** | 11% |

With 2,000 titles: 100%, 99%, 76%, 86%, 90%, and 28% of absent words show something. Half the time Chaya then lists two
titles or fewer; nucleo lists 18 for a word spelt right, and over 100 for a four-letter one with a slip. The table counts
being listed, not the place in the list: nucleo ranks what it finds, while Chaya's lists keep their order, so a long list
of poor matches would sit in front of the right one.

The first column matters most. Half of the searches with every word spelt right failed before, because two words had to
stand side by side. Taking the words one by one mends that with no guessing at all.

The other limits tried (one slip from 5 letters and two from 9, as Meilisearch; 4 and 8, as Algolia): starting at 5
finds only 22% of four-letter slips; letting four letters match the start of a word shows something for 17% of absent
words instead of 11%.

**Speed.** On a computer: names, 3,516 titles, 6 to 33 ms, of which most is a search nothing holds. Lines, 100,000 in 200
videos: 30 to 40 ms as typed, 0.1 to 0.3 s for the nearest. The address bar's suggestions over 10,000 pages, 17 ms with
the database. Phones are slower than that computer and were not measured. All of it runs off the main thread, as typing
pauses, except filtering the short lists already on the screen.

## Why not a library

- **[nucleo](https://github.com/helix-editor/nucleo), fzf, skim.** They look for the letters in order with gaps, which
  suits short forms of file paths ("srclib"). They do not mend spelling: "medison" never finds *madison*
  ([fzf #2272](https://github.com/junegunn/fzf/issues/2272), [#3648](https://github.com/junegunn/fzf/issues/3648)). In a
  long title nearly any letters can be found in order, hence the 62% above. zoxide turned such matching down as
  [unpredictable](https://github.com/ajeetdsouza/zoxide/issues/34). nucleo is also Rust only, so the phone would need it
  compiled in.
- **[FTS5's trigram index](https://sqlite.org/fts5.html).** Android's own SQLite
  [does not have FTS5](https://issuetracker.google.com/issues/146824830). It is quick substring search, not
  spelling: a slip changes up to three trigrams, and words under three letters find nothing.
- **[Room's FTS4](https://developer.android.com/reference/androidx/room/Fts4).** Whole words and their starts only, so it
  finds less than before, for a table and a migration to keep in step. It pays from
  [thousands of rows](https://proandroiddev.com/scaling-android-search-room-fts4-vs-sql-like-b2a8232cbd12) read from disk;
  these lists are in memory.
- **tantivy, Meilisearch, Typesense.** Search engines, for far more than a person saves. Their rules are what was worth
  having.
- **OpenDirectoryDownloader and ODCrawler.** Indexes of other people's servers: a different thing from finding what is
  yours.

## Where the rules come from

- Slips allowed by length: [Meilisearch](https://www.meilisearch.com/docs/capabilities/full_text_search/relevancy/typo_tolerance_settings)
  (5 and 9), [Algolia](https://www.algolia.com/doc/guides/managing-results/optimize-search-results/typo-tolerance)
  (4 and 8), [Typesense](https://typesense.org/docs/30.2/api/search.html) (4 and 7). A first letter wrong counting twice is
  Meilisearch's and Algolia's too.
- Only when nothing matches: Typesense's `typo_tokens_threshold`, and Algolia's `typoTolerance: min`, which it advises for
  lists sorted by something other than closeness, as these are.
- Numbers as typed: Algolia's
  [`allowTyposOnNumericTokens`](https://www.algolia.com/doc/api-reference/api-parameters/allowTyposOnNumericTokens).
- How people misspell: 87% of misspelt PubMed searches were
  [one edit away and 12% two](https://pmc.ncbi.nlm.nih.gov/articles/PMC2137159/); on phones a wrong letter is over half of
  the slips and a missing one a third ([Aalto, 37,000 people](https://userinterfaces.aalto.fi/typing37k/)). The nearest to
  this problem is Snapchat's [search on the phone itself](https://arxiv.org/html/2211.02767v2).
- Saying that it is a guess: [Nielsen Norman Group](https://www.nngroup.com/articles/search-no-results-serp/) and
  [Baymard](https://baymard.com/research-articles/no-results-page).

## Left out on purpose

- **Initials** ("lotr") and **letters in order with gaps**: both show something for almost anything typed.
- **The site's name as a word to search for:** the chips do that, and "interest" would list every Pinterest save.
- **Keys beside each other** counting as less than a slip: it needs to know the keyboard.
- **Writing one script in another** ("privet" for "привет"): Android has it only from API 29, and Chaya runs from 26.
