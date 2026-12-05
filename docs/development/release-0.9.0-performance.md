# Vernac 0.9.0 warm-path measurement

Measured on 5 December 2026 using the 0.9.0 CLI from
`234c6409f067d37ef7c984bd5303c75ae2a0a8b8`, JDK 25.0.5.1 and Maven
3.9.16. The GitHub Actions comparison uses
`9f5050e84b38373ff2baf9167c6df2c5a7117bd3`, before the workspace-fragment
example was added. The samples differ in host, fixture size and run length.
Use the CI results to establish reproducibility outside the local sandbox.

| Workload over shared MCP | Local session p95 range | GitHub Actions session p95 range | Target |
| --- | ---: | ---: | ---: |
| View diagnostics | 149–204 ms | 102–113 ms | 100 ms |
| Document deletion behavior and its affected MVC scenarios | 2,289–3,088 ms | 1,491–1,498 ms | 500 ms |
| Delivery invariant and its affected scenario | 290–450 ms | 224–258 ms | 500 ms |

Each range spans three warm sessions. Local diagnostics used 100 measured
edits per session and local scenario paths used 35. CI used 100 per session.
Both runs discarded 20 warm-up edits per session. Local direct-daemon
execution of the deletion workload gave a 3,152 ms p95 over 25 measured
edits, with 20 warm-ups, on the same project and compiler. An assertion-only
MVC edit measured 1,638 ms p95 over 25 measured shared MCP edits. The repository's
`tools/benchmark-saved-scenarios.py` benchmark records the expected
scenario selections and outcomes alongside timings.

The behavior budget is exceeded on both hosts and without the MCP bridge.
The data does not isolate the effect of host speed or sandboxing: the
reference application also grew between commits. The
[reference CI run](https://github.com/DannyReinhold/vernac/actions/runs/47557541435)
contains all raw samples. The same-commit GitHub candidate stopped during
Maven setup with HTTP 429 before collecting timings.

## Where the time goes

A separate direct-daemon probe instrumented the existing executor locally.
It measured twelve edits per workload after six warm-ups. These are medians
of phases, rather than decompositions of the end-to-end p95 figures.

| Phase | Behavior edit | Scenario assertion edit |
| --- | ---: | ---: |
| Generate the application and render Java source | 1,131 ms | 1,131 ms |
| Compile or restore the application | 557 ms | 5 ms |
| Compile or restore the scenario bridge | 90 ms | 106 ms |
| Run the selected scenarios | 88 ms | 98 ms |

The executor generated 216 Java source files in both workload variants.
The behavior edit missed the whole-application compilation cache on all
measured edits. The scenario-only edit hit it every time, but application
generation still ran before the cache check. The application compilation
phase after a behavior edit recorded a median 545 ms of request-thread CPU
time. That phase is largely active work in this measurement. An independent
JFR recording also showed substantial javac activity. These observations
identify two points to investigate, first generation before the cache check,
then the scope of recompilation after a behavior change. A smaller model control
kept the same behavior and scenarios while excluding the separate draft,
catalog and workspace sources. This reduced the generated source count to
114, and the median compilation phase to 316 ms. Application generation
still took 1,058 ms. The short control's end-to-end p95 was variable, so
compare these phase medians rather than treating it as a new release budget
measurement.

## Reproduce

After building the candidate and running the compiler and Document Workspace
scenario tests, use the packaged CLI:

```sh
python3 tools/benchmark-saved-scenarios.py --transport mcp-shared \
  --launcher /path/to/vernac --workload delete-behavior --max-p95-ms 500
python3 tools/benchmark-saved-scenarios.py --transport daemon \
  --workload delete-behavior --max-p95-ms 500
```

Record behavior, view diagnostics and delivery invariant results against
the candidate. Performance changes are a separate decision from the
syntax and contract freeze.

See the [incremental build plan](release-0.9.0-incremental-build.md) for the
proposed implementation sequence and verification gates.
