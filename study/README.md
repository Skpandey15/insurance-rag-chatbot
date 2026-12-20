# Study folder

Hands-on labs for the 4-week RAG and agents path. Each week has a folder with a markdown lesson and runnable Java labs
that compile against this project's classpath (the Anthropic SDK is already a dependency).

| Folder | Status |
|---|---|
| `week1/` | **Ready.** `Week1_LLM_API_Basics.md` plus 5 labs. Lab 0 runs offline; labs 1-4 need credentials. |
| Week 2 | Covered by the RAG project itself: see the top-level `README.md`. |
| Weeks 3-4 | Specs only, in the same guide (Sections 3-4). Not built yet. |

Run a lab: `study/run.sh week1/Week1OfflineLoop` (from the project root). Build output goes to `study/.build/`, which you can delete.
The longer study guide for the whole path is kept outside this repository.
