Feature: Claude Code drives the tool loop against isaac's MCP tools (isaac-5xn7)

  A claude-code turn spawns one `claude` process (stream-json in/out, no
  claude tools, `--mcp-config` pointing straight at THIS turn's own loopback
  listener) and lets Claude Code run the native tool loop. There is no fence
  path and no `:drives-tool-loop?` setting (isaac-izc1): a failure to come up
  is provider weather, retried in driven mode. Every tool call still executes
  through the drive's tool function via the per-turn MCP registry
  (isaac-zocg), so the transcript, comm events, and per-cycle token stamps
  are identical to the default loop (isaac-1sdl). Isaac owns the transcript:
  one process per turn, history replayed as text, thinking persisted as
  reckoning, compaction between turns only.
  Decisions (2026-09-03, Micah): one CLI process per turn; thinking blocks
  persist as reckoning (excluded from prompt and recall); title side call —
  find the switch or log its cost.

  Background:
    Given an Isaac root at "target/test-state"
    And config:
      | key        | value  |
      | log.output | memory |
    And the isaac EDN file "config/providers/claude-code.edn" exists with:
      | path              | value  |
      | command           | claude |
    And the isaac EDN file "config/models/sub-sonnet.edn" exists with:
      | path     | value  |
      | model    | sonnet |
      | provider | claude-code |
    And the isaac EDN file "config/crew/thinker.edn" exists with:
      | path  | value       |
      | model | sub-sonnet  |
      | soul  | Think hard. |
    And the crew "thinker" allows tools: "exec/run"
    And the following sessions exist:
      | name | crew    |
      | main | thinker |

  Scenario: a turn with one tool call persists the pair, the reply, and the final cycle as the gauge
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                              |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}}                  |
      | 1     | usage    | {"input_tokens":200,"cache_read_input_tokens":50,"cache_creation_input_tokens":10} |
      | 2     | text     | hi came back                                                         |
      | 2     | usage    | {"input_tokens":260,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}  |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And session "main" has transcript matching:
      | type       | message.role | message.content | name      |
      | toolCall   |              |                 | exec__run |
      | toolResult |              | #"hi"           |           |
      | message    | assistant    | hi came back    |           |
    And the following sessions match:
      | name | last-input-tokens | turn-input-tokens |
      | main | 320               | 580               |
    And the log has entries matching:
      | event             | provider | driver   |
      | :turn/loop-driver | claude-code | provider |

  Scenario: a multi-cycle turn persists pairs in feed order
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                             |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo one"}} |
      | 2     | tool_use | {"name":"exec__run","input":{"command":"echo two"}} |
      | 3     | text     | both done                                           |
    When the user sends "twice" on session "main"
    Then session "main" has transcript matching:
      | type       | message.role | message.content |
      | toolCall   |              | #"echo one"     |
      | toolResult |              | #"one"          |
      | toolCall   |              | #"echo two"     |
      | toolResult |              | #"two"          |
      | message    | assistant    | both done       |
    And the memory comm has events matching:
      | event       | cycle |
      | cycle-start | 1     |
      | cycle-start | 2     |
      | cycle-start | 3     |

  Scenario: text and thinking deltas reach the comm in order; thinking persists as reckoning and stays out of the next prompt
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                 |
      | 1     | thinking | weighing the options    |
      | 1     | text     | here is my answer       |
    When the user sends "think then answer" on session "main"
    Then the memory comm has events matching:
      | event     | text                 |
      | reckoning | weighing the options |
      | chatter   | here is my answer    |
    And session "main" has transcript matching:
      | type      | message.role | message.content      | text                 |
      | reckoning |              |                      | weighing the options |
      | message   | assistant    | here is my answer    |                      |
    When the user sends "and again" on session "main"
    Then the fake Claude Code received on stdin:
      | type | message.role | message.content |
      | user | user         | #"(?s).*think then answer.*here is my answer.*</conversation_history>.*and again" |

  Scenario: thinking deltas with no text leave no reasoning block and the turn stays clean (isaac-ddls)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload           |
      | 1     | thinking |                   |
      | 1     | text     | here is my answer |
    When the user sends "think then answer" on session "main"
    Then session "main" has transcript matching:
      | type    | message.role | message.content   |
      | message | assistant    | here is my answer |
    And the log has no entries matching:
      | event                            |
      | :chat/provider-contract-violated |

  Scenario: cancel mid-loop terminates the process and the turn ends cancelled
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                             |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"while :; do sleep 1; done"}} |
      | 2     | text     | never sent                                          |
    When the user sends "slow" on session "main"
    And the turn is cancelled on session "main" after 1 tool call
    Then the turn result is:
      | key    | value      |
      | status | :cancelled |
    And the fake Claude Code was terminated
    And session "main" has transcript matching:
      | type     | message.role | message.content |
      | toolCall |              | #"while :; do sleep 1; done"     |
    And the log has entries matching:
      | event                    | provider |
      | :claude/driver-terminated | claude   |

  Scenario: prior turns ride in the live prompt envelope before the live prompt
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | first   |
    When the user sends "one" on session "main"
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | second  |
    When the user sends "two" on session "main"
    Then the fake Claude Code received on stdin:
      | type | message.role | message.content |
      | user | user         | #"(?s).*<conversation_history>.*one.*first.*</conversation_history>.*two.*" |
    And the fake Claude Code was invoked with:
      | arg                       | value       |
      | --input-format            | stream-json |
      | --output-format           | stream-json |
      | --tools                   |             |
      | --strict-mcp-config       |             |
      | --no-session-persistence  |             |

  Scenario: text that arrives only as content_block_delta stream events becomes the reply (isaac-0lyh)
    Claude Code 2.1.236 with --include-partial-messages emits the reply as
    stream_event/content_block_delta/text_delta chunks, then message events,
    then one result event with stop_reason end_turn and usage. The driver
    must build the reply from those shapes, not only from a final text block.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind        | payload                                                                                       |
      | 1     | text_delta  | po                                                                                            |
      | 1     | text_delta  | ng                                                                                            |
      | 1     | usage       | {"input_tokens":2,"cache_read_input_tokens":3289,"cache_creation_input_tokens":5473}           |
    When the user sends "Reply with exactly: pong" on session "main"
    Then the response is "pong"
    And session "main" has transcript matching:
      | type    | message.role | message.content |
      | message | assistant    | pong            |
    And the following sessions match:
      | name | last-input-tokens |
      | main | 8764              |
    And the log has entries matching:
      | event               | provider | exit-code | result-event |
      | :claude/driver-exit | claude   | 0         | true         |

  Scenario: a session limit after the cycles have run is weather, not a fence fallback (isaac-2sxf)
    The seat's five-hour window closed mid-turn. Running the CLI again without
    MCP only meets the same wall, and its init event is not an answer: the turn
    suspends on :wall and resumes when the window reopens.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                                            |
      | 1     | tool_use     | {"name":"exec__run","input":{"command":"echo hi"}}                                  |
      | 1     | usage        | {"input_tokens":200,"cache_read_input_tokens":50,"cache_creation_input_tokens":10}  |
      | 2     | error_result | You've hit your session limit · resets 4:40pm (America/Phoenix)                     |
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value |
      | suspended | true  |
      | reason    | :wall |
    And the fake Claude Code was invoked exactly once
    And session "main" has no transcript entry containing "subtype"
    And the log has no entries matching:
      | event                   |
      | :claude/driver-fallback |

  Scenario: a session limit on the very first invocation is weather too (isaac-2sxf)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                         |
      | 1     | error_result | You've hit your session limit · resets 4:40pm (America/Phoenix) |
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value |
      | suspended | true  |
      | reason    | :wall |
    And the fake Claude Code was invoked exactly once
    And the log has no entries matching:
      | event                   |
      | :claude/driver-fallback |

  Scenario: a weekly limit is a wall, not an MCP outage (isaac-etqx)
    "You've hit your weekly limit" is the sentence the CLI used on zanebot.
    It is the same wall as a session limit. The :mcp-unavailable catch-all
    stays for a real MCP failure, and a wall walks the crew's model fallback.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                      |
      | 1     | error_result | You've hit your weekly limit · resets 2am (America/Phoenix) |
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value |
      | suspended | true  |
      | reason    | :wall |
    And the fake Claude Code was invoked exactly once
    And the log has no entries matching:
      | event                   |
      | :claude/driver-fallback |

  Scenario: MCP failing to come up suspends the turn as weather, not a fenced reply (isaac-izc1)
    Fence mode is gone: a driven turn that can't bring MCP up doesn't fall back
    to a hand-parsed text reply and it doesn't end :llm-error either. It's
    provider weather like any other wall, classified :mcp-unavailable, with a
    single CLI invocation — no second, fenced attempt.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | unused  |
    And the fake Claude Code fails MCP initialization
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value            |
      | suspended | true             |
      | reason    | :mcp-unavailable |
    And session "main" has no transcript entry containing "unused"
    And the fake Claude Code was invoked exactly once
    And the log has no entries matching:
      | event                   |
      | :claude/driver-fallback |

  Scenario: the suspended turn resumes in driven mode once MCP initializes cleanly (isaac-izc1)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | unused  |
    And the fake Claude Code fails MCP initialization
    When the user sends "run it" on session "main" at "2026-04-21T10:00:00Z"
    Then a turn marker exists for session "main" with:
      | key       | value            |
      | suspended | true             |
      | reason    | :mcp-unavailable |
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                             |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}}  |
      | 2     | text     | hi came back                                        |
    When the resume sweep runs at "2026-04-21T10:01:00Z"
    And the turn ends on session "main"
    Then session "main" has transcript matching:
      | type       | message.role | message.content |
      | toolCall   |              |                 |
      | toolResult |              |                 |
      | message    | assistant    | hi came back    |
    And the fake Claude Code was invoked with:
      | arg                 | value       |
      | --strict-mcp-config |             |
      | --mcp-config        | #".*\.json" |
    And no turn marker exists for session "main"

  Scenario: a weekly usage limit is weather too, with no prior conditions (isaac-izc1)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                    |
      | 1     | error_result | You've hit your weekly usage limit · resets Mon 5am (UTC)  |
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value |
      | suspended | true  |
      | reason    | :wall |
    And the fake Claude Code was invoked exactly once

  Scenario: repeated MCP failure escalates to an attention notice after the retry budget (isaac-izc1)
    Given config:
      | key                          | value       |
      | turn.suspended-attention-ms  | 0           |
      | attention.notify.comm        | discord     |
      | attention.notify.target      | boiler-room |
    And a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | unused  |
    And the fake Claude Code fails MCP initialization
    When the user sends "run it" on session "main" at "2026-04-21T10:00:00Z"
    Then a turn marker exists for session "main" with:
      | key           | value            |
      | suspended     | true             |
      | reason        | :mcp-unavailable |
      | suspend-count | 1                |
    Given the resume sweep runs at "2026-04-21T10:01:00Z"
    Then a turn marker exists for session "main" with:
      | key              | value            |
      | suspended        | true             |
      | reason           | :mcp-unavailable |
      | suspend-count    | 2                |
      | attention-posted | true             |
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value                      |
      | comm    | :discord                   |
      | target  | boiler-room                |
      | content | contains "main" and "mcp"  |

  Scenario: a tool-less completion still works without MCP (isaac-izc1)
    A crew with no allowed tools has nothing for MCP to serve; the turn is a
    plain completion and never wires up the per-turn listener at all.
    Given the isaac EDN file "config/crew/scribe.edn" exists with:
      | path  | value              |
      | model | sub-sonnet         |
      | soul  | Summarize plainly. |
    And the following sessions exist:
      | name   | crew   |
      | digest | scribe |
    And a fake Claude Code on the path scripted with:
      | cycle | kind | payload  |
      | 1     | text | the gist |
    When the user sends "summarize this" on session "digest"
    Then the response is "the gist"
    And the fake Claude Code was invoked with:
      | arg               | value |
      | (no --mcp-config) |       |

  Scenario: a turn walled on its last request keeps the usage of the cycles that finished (isaac-ewxh)
    Seventy-nine cycles of work are not free because the eightieth request met
    the wall: the session keeps their sums and the gauge keeps the last cycle's
    prompt size, and the driver's exit line carries the turn's cost.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                                                        |
      | 1     | tool_use     | {"name":"exec__run","input":{"command":"echo one"}}                                             |
      | 1     | usage        | {"input_tokens":200,"output_tokens":7,"cache_read_input_tokens":50,"cache_creation_input_tokens":10} |
      | 2     | tool_use     | {"name":"exec__run","input":{"command":"echo two"}}                                             |
      | 2     | usage        | {"input_tokens":260,"output_tokens":7,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}  |
      | 3     | tool_use     | {"name":"exec__run","input":{"command":"echo three"}}                                           |
      | 3     | usage        | {"input_tokens":300,"output_tokens":7,"cache_read_input_tokens":70,"cache_creation_input_tokens":0}  |
      | 4     | error_result | You've hit your session limit · resets 4:40pm (America/Phoenix)                                 |
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And the following sessions match:
      | name | last-input-tokens | turn-input-tokens |
      | main | 370               | 950               |
    And the log has entries matching:
      | event               | provider | cycles | input-tokens | cache-read-tokens | cache-write-tokens | output-tokens |
      | :claude/driver-exit | claude   | 3      | 760          | 180               | 10                 | 21            |

  Scenario: three clean cycles tally the sums they always did (isaac-ewxh)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                                                        |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo one"}}                                             |
      | 1     | usage    | {"input_tokens":200,"output_tokens":7,"cache_read_input_tokens":50,"cache_creation_input_tokens":10} |
      | 2     | tool_use | {"name":"exec__run","input":{"command":"echo two"}}                                             |
      | 2     | usage    | {"input_tokens":260,"output_tokens":7,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}  |
      | 3     | text     | all done                                                                                        |
      | 3     | usage    | {"input_tokens":300,"output_tokens":9,"cache_read_input_tokens":70,"cache_creation_input_tokens":0}  |
    When the user sends "run it" on session "main"
    Then the response is "all done"
    And the following sessions match:
      | name | last-input-tokens | turn-input-tokens |
      | main | 370               | 950               |

  Scenario: stdin carries stream-json user envelopes, never bare role/content lines (isaac-6z4r)
    The real CLI (2.1.236) ignores a bare {"role":…,"content":…} line, reads
    EOF and exits 0 with no output. Every stdin line must be
    {"type":"user","message":{"role":"user","content":…}}; prior turns are
    replayed as text inside user messages (assistant history is prose, since
    stream-json input accepts only user messages).
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | first   |
    When the user sends "one" on session "main"
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | second  |
    When the user sends "two" on session "main"
    Then the fake Claude Code received on stdin:
      | type | message.role | message.content |
      | user | user         | #"(?s).*one.*first.*two.*" |
    And the fake Claude Code received no bare stdin lines

  Scenario: a driven turn's MCP config names an HTTP server at this turn's own listener, no command (isaac-mbnb)
    Claude Code's HTTP MCP client talks to the per-turn listener directly —
    no bridge process, no command/args, just a URL and a bearer header.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                            |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}} |
      | 2     | text     | hi came back                                       |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And the fake Claude Code was invoked with:
      | arg                 | value          |
      | --strict-mcp-config |                |
      | --mcp-config        | #".*\.json"    |
    And the MCP config handed to the fake Claude Code names server "isaac" as HTTP:
      | value                                                          |
      | #"^type=http url=http://127\.0\.0\.1:[0-9]+ authorization=Bearer [0-9a-f-]{36}$" |

  Scenario: a driven turn's system prompt carries no textual tool-call protocol (isaac-lrvb)
    On the driven path the tools are native MCP tools; teaching the fence
    protocol makes Claude Code answer with a <tool_call> fence as text
    (field smoke 2026-09-08 18:05Z, module 0.1.4) instead of calling the tool.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                            |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}} |
      | 2     | text     | hi came back                                       |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And the fake Claude Code was invoked with:
      | arg             | value                              |
      | --system-prompt | #"(?s)(?!.*<tool_call>)(?!.*tool_call>).*" |
    And session "main" has transcript matching:
      | type       | message.role | name      |
      | toolCall   |              | exec__run |
      | toolResult |              |           |
      | message    | assistant    |           |

  Scenario: the turn's nonce and listener are private to the driven turn, never the server's own port or token (isaac-mbnb)
    Given the isaac EDN file "config/isaac.edn" exists with:
      | path              | value          |
      | http.port       | 7912           |
      | http.auth.token | harbor-secret  |
    And a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                            |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}} |
      | 2     | text     | hi came back                                       |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And the MCP config handed to the fake Claude Code names server "isaac" as HTTP:
      | value                                                     |
      | #"^(?!.*7912)(?!.*harbor-secret)(?!.*--token).+$"          |

  Scenario: a provider of type claude-code under another name drives the turn (isaac-ejj3)
    Given the isaac EDN file "config/providers/harbor.edn" exists with:
      | path              | value       |
      | type              | claude-code |
      | command           | claude      |
    And the isaac EDN file "config/models/harbor-sonnet.edn" exists with:
      | path     | value  |
      | model    | sonnet |
      | provider | harbor |
    And the isaac EDN file "config/crew/deckhand.edn" exists with:
      | path  | value         |
      | model | harbor-sonnet |
      | soul  | Think hard.   |
    And the following sessions exist:
      | name   | crew     |
      | harbor | deckhand |
    And a fake Claude Code on the path scripted with:
      | cycle | kind | payload        |
      | 1     | text | harbor answers |
    When the user sends "ahoy" on session "harbor"
    Then the response is "harbor answers"
    And the fake Claude Code was invoked exactly once

  Scenario: a pending MCP server at init is not a failure — the turn proceeds and the tools arrive (isaac-o2fh)
    Claude Code emits its init event before the stdio server has answered;
    the isaac server shows "pending" for the first second of every turn.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind       | payload                                                                     |
      | 1     | mcp_status | {"mcp_servers":[{"name":"isaac","status":"pending"}],"tools":[]}            |
      | 1     | tool_use   | {"name":"exec__run","input":{"command":"echo hi"}}                          |
      | 2     | text       | hi came back                                                                |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And session "main" has transcript matching:
      | type       | message.role | name      |
      | toolCall   |              | exec__run |
      | toolResult |              |           |
      | message    | assistant    |           |
    And the log has entries matching:
      | event              | provider | servers                    |
      | :claude/mcp-status | claude   | #"(?s).*isaac.*pending.*" |
    And the log has no entries matching:
      | event                   |
      | :claude/driver-fallback |

  Scenario: an MCP tool call is executed once, under isaac's tool name, and recorded from the listener's result (isaac-1tmw)
    Claude Code names MCP tools mcp__<server>__<tool>. The listener executes the
    call through the turn registry; the driver must record that pair under
    isaac's own name (exec__run) and never re-dispatch the call through the
    drive's tool function. Field run 2026-09-08 20:15Z: seven toolResults for
    one command, six of them "unknown tool: mcp__isaac__exec__run".
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                            |
      | 1     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo hi"}}     |
      | 2     | text     | hi came back                                                       |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And session "main" has transcript matching:
      | type       | message.role | name      | message.content |
      | toolCall   |              | exec__run |                 |
      | toolResult |              |           | #"(?s).*hi.*"   |
      | message    | assistant    |           | hi came back    |
    And session "main" has 5 transcript entries
    And the fake Claude Code was invoked exactly once

  Scenario: one CLI process serves the whole turn — tool cycles do not respawn Claude Code (isaac-1tmw)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                            |
      | 1     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo one"}}    |
      | 2     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo two"}}    |
      | 3     | text     | both done                                                          |
    When the user sends "twice" on session "main"
    Then the response is "both done"
    And the fake Claude Code was invoked exactly once
    And the log has entries matching:
      | event               | provider | events                          |
      | :claude/driver-exit | claude   | #"(?s).*\"result\" 1.*"          |

  Scenario: the reply is assembled from the stream once — deltas and the trailing assistant message are the same text, not concatenated (isaac-1tmw)
    The real CLI emits the reply as text_delta chunks AND repeats it in the
    trailing assistant message event; the driver must not append both.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind        | payload      |
      | 1     | text_delta  | mcp-loop     |
      | 1     | text_delta  | -ok          |
      | 1     | text        | mcp-loop-ok  |
    When the user sends "Reply with exactly: mcp-loop-ok" on session "main"
    Then the response is "mcp-loop-ok"

  Scenario: text before a tool call is an aside, not part of the reply (isaac-8slm)
    Field run 2026-09-08 22:09Z (module 0.1.7): the model said "OK", called
    the tool, then answered "mcp-loop-ok"; the reply arrived as "OKmcp-loop-ok".
    Per scuttlebutt, text followed by tools resolves into an aside; only the
    final cycle's text is the reply.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                            |
      | 1     | text     | OK                                                                 |
      | 1     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo hi"}}     |
      | 2     | text     | hi came back                                                       |
    When the user sends "run it" on session "main" via memory comm
    Then the response is "hi came back"
    And the memory comm has events matching:
      | event | text         |
      | aside | OK           |
      | reply | hi came back |
    And session "main" has transcript matching:
      | type       | message.role | message.content |
      | toolCall   |              |                 |
      | toolResult |              | #"(?s).*hi.*"   |
      | message    | assistant    | hi came back    |

  Scenario: the final text appears three times in the real stream and is used exactly once (isaac-g2z8)
    Claude Code 2.1 emits the reply as text_delta chunks, then an assistant
    message event carrying the full text, then a result event whose "result"
    field carries it again. Field runs: 0.1.6 doubled it (deltas + message),
    0.1.8 doubled it again (message + result). One source, once — prefer the
    result event's text when present.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload      |
      | 1     | text_delta   | mcp-loop     |
      | 1     | text_delta   | -ok          |
      | 1     | text         | mcp-loop-ok  |
      | 1     | result_text  | mcp-loop-ok  |
    When the user sends "Reply with exactly: mcp-loop-ok" on session "main"
    Then the response is "mcp-loop-ok"
    And session "main" has transcript matching:
      | type    | message.role | message.content |
      | message | assistant    | mcp-loop-ok     |

  Scenario: a driven turn reports context size from its final cycle (isaac-g71i, isaac-o13p)
    The last provider response is the turn's final answer, so its usage is
    that cycle's own prompt size. The session gauge is that same final
    report: a valid final cycle wins over the first-cycle gauge (isaac-o13p).
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                                            |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"echo hi"}}                                 |
      | 1     | usage    | {"input_tokens":200,"cache_read_input_tokens":50,"cache_creation_input_tokens":10} |
      | 2     | text     | hi came back                                                                       |
      | 2     | usage    | {"input_tokens":260,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}  |
    When the user sends "run it" on session "main"
    Then the response is "hi came back"
    And the last provider response matches:
      | key                     | value        |
      | content                 | hi came back |
      | stop-reason             | :end-turn    |
      | usage.prompt-tokens     | 320          |
      | usage.cache-read-tokens | 60           |
    And the following sessions match:
      | name | last-input-tokens | turn-input-tokens |
      | main | 320               | 580               |

  Scenario: replayed tool cycles stamp once, and a figure above the window is not the gauge (isaac-8cur, isaac-6ef2)
    A CLI that reports its tool calls only in the final result leaves the driver
    to replay them as cycles after the fact. Those cycles never met the model.
    Field run 2026-09-20 20:15:39Z (isaac-verify, opus): 27 tool calls produced 27
    identical stamps inside 153ms, each one re-reading the whole transcript.
    Only one stamp is written. The 802832 figure is a turn total, not a prompt
    size (captured 2026-09-29: the result's usage is the sum of the cycles).
    A figure above the context window is never stored as the gauge.
    Given the isaac EDN file "config/models/sub-sonnet.edn" exists with:
      | path           | value       |
      | model          | sonnet      |
      | provider       | claude-code |
      | context-window | 200000      |
    And a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                                            |
      | 1     | tool_use     | {"name":"exec__run","input":{"command":"echo one"}}                                |
      | 1     | tool_use     | {"name":"exec__run","input":{"command":"echo two"}}                                |
      | 1     | text         | both done                                                                          |
      | 1     | usage        | {"input_tokens":1200,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}  |
      | 1     | result_usage | {"input_tokens":802832,"cache_read_input_tokens":0,"cache_creation_input_tokens":0} |
    And the fake Claude Code reports tool calls only in its final result
    When the user sends "twice" on session "main"
    Then the response is "both done"
    And the following sessions match:
      | name | last-input-tokens |
      | main | 1200              |
    And the log has 0 entries with event ":session/stamp-implausible"

  Scenario: the gauge is the final request's prompt size, not the result's turn total (isaac-6ef2, isaac-o13p)
    The real CLI (Claude Code 2.1.282, captured 2026-09-29) puts each request's
    own usage on its assistant message and the SUM of those prompt sizes on the
    result. A two-cycle capture: assistant prompts 33466 then 33588, result
    total 67054. The result's sum is turn spend, never the gauge. The gauge is
    the final request's own prompt size: a valid final report wins over the
    first-cycle gauge (isaac-o13p). A deployment on 2026-09-28 17:21Z stored 4,757,749 on
    a 1,000,000 window and compacted a 63,819-token transcript.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                                                 |
      | 1     | tool_use     | {"name":"exec__run","input":{"command":"echo one"}}                                     |
      | 1     | usage        | {"input_tokens":10,"cache_read_input_tokens":13689,"cache_creation_input_tokens":8679}  |
      | 2     | tool_use     | {"name":"exec__run","input":{"command":"echo two"}}                                     |
      | 2     | usage        | {"input_tokens":8,"cache_read_input_tokens":22368,"cache_creation_input_tokens":8235}   |
      | 3     | text         | both done                                                                               |
      | 3     | usage        | {"input_tokens":8,"cache_read_input_tokens":30603,"cache_creation_input_tokens":9154}   |
      | 3     | result_usage | {"input_tokens":26,"cache_read_input_tokens":66660,"cache_creation_input_tokens":26068} |
    When the user sends "twice" on session "main"
    Then the response is "both done"
    And the following sessions match:
      | name | last-input-tokens | turn-input-tokens |
      | main | 39765             | 92754             |

  Scenario: two claude-code providers spawn the CLI with their own environments (isaac-12fo)
    Micah holds several Claude Code subscriptions. `CLAUDE_CONFIG_DIR` isolates
    the CLI's login, not merely its settings, so a provider that carries its own
    environment drives its own subscription. Neither provider's value may reach
    the other, and `ANTHROPIC_API_KEY` stays stripped even when a provider's
    `:env` supplies it.
    Given the isaac EDN file "config/providers/claude-a.edn" exists with:
      | path                  | value             |
      | type                  | claude-code       |
      | command               | claude            |
      | env.CLAUDE_CONFIG_DIR | /tmp/cc-a         |
      | env.ANTHROPIC_API_KEY | sk-should-be-gone |
    And the isaac EDN file "config/providers/claude-b.edn" exists with:
      | path                  | value       |
      | type                  | claude-code |
      | command               | claude      |
      | env                   | {"CLAUDE_CONFIG_DIR" "/tmp/cc-b"} |
    And the isaac EDN file "config/models/sonnet-a.edn" exists with:
      | path     | value    |
      | model    | sonnet   |
      | provider | claude-a |
    And the isaac EDN file "config/models/sonnet-b.edn" exists with:
      | path     | value    |
      | model    | sonnet   |
      | provider | claude-b |
    And the isaac EDN file "config/crew/hand-a.edn" exists with:
      | path  | value       |
      | model | sonnet-a    |
      | soul  | Think hard. |
    And the isaac EDN file "config/crew/hand-b.edn" exists with:
      | path  | value       |
      | model | sonnet-b    |
      | soul  | Think hard. |
    And the following sessions exist:
      | name    | crew   |
      | alpha   | hand-a |
      | beta    | hand-b |
    And a fake Claude Code on the path scripted with:
      | cycle | kind | payload      |
      | 1     | text | from alpha   |
    When the user sends "who are you" on session "alpha"
    Then the response is "from alpha"
    And the fake Claude Code was invoked with:
      | arg                                | value |
      | (env CLAUDE_CONFIG_DIR=/tmp/cc-a)  |       |
      | (no ANTHROPIC_API_KEY in env)      |       |
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload    |
      | 1     | text | from beta  |
    When the user sends "who are you" on session "beta"
    Then the response is "from beta"
    And the fake Claude Code was invoked with:
      | arg                                | value |
      | (env CLAUDE_CONFIG_DIR=/tmp/cc-b)  |       |


  Scenario: the CLI's prompt-too-long result is a context overflow, not a generic error (isaac-166j)
    isaac-work-2 and -3 dead-lettered five hails on 2026-09-20 on a CLI result
    with terminal_reason prompt_too_long, api_error_status 400 and zero usage,
    logged as a generic :llm-error. It is the CLI's form of a provider's
    prompt-length 400: the drive compacts and retries once, and an overflow
    that survives the retry parks the turn as context-exhausted.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind         | payload                                                                                                          |
      | 1     | error_result | Prompt is too long · the request is ~1262766 tokens (limit 1000000) but this conversation is only ~596414 tokens |
    When the user sends "run it" on session "main"
    Then the turn result is unavailable with retry-after-ms 300000 and reason context-exhausted
    And the log has entries matching:
      | level | event                    | session |
      | :warn | :drive/context-exhausted | main    |

  Scenario: a claude command that cannot be started parks as launch-failed, with the cause on the marker and in the log (isaac-y3wm)
    On 2026-11-11 a JDK upgrade under a running server broke process spawning
    ("Cannot run program claude: Failed to exec spawn helper"). For 8.5 hours
    every driven turn parked as :mcp-unavailable, and nothing on the turn path
    recorded the real error. A process that cannot be started is weather of
    its own kind: the turn parks as :launch-failed and carries the message.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | unused  |
    And the fake Claude Code fails to start with "Cannot run program claude: Failed to exec spawn helper"
    When the user sends "run it" on session "main"
    Then the turn result is "suspended"
    And a turn marker exists for session "main" with:
      | key       | value                         |
      | suspended | true                          |
      | reason    | :launch-failed                |
      | message   | #"(?s).*Cannot run program.*" |
    And session "main" has no transcript entry containing "unused"
    And the log has entries matching:
      | level | event                | reason         | message                       |
      | :warn | :claude/turn-weather | :launch-failed | #"(?s).*Cannot run program.*" |

  Scenario: a repeated launch failure escalates to an attention notice that names the cause (isaac-y3wm)
    The parked-turn notice said only "suspended (mcp-unavailable)", which
    pointed away from the fix. The notice carries the failure message.
    Given config:
      | key                          | value       |
      | turn.suspended-attention-ms  | 0           |
      | attention.notify.comm        | discord     |
      | attention.notify.target      | boiler-room |
    And a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | unused  |
    And the fake Claude Code fails to start with "Cannot run program claude: Failed to exec spawn helper"
    When the user sends "run it" on session "main" at "2026-04-21T10:00:00Z"
    Then a turn marker exists for session "main" with:
      | key           | value          |
      | reason        | :launch-failed |
      | suspend-count | 1              |
    Given the resume sweep runs at "2026-04-21T10:01:00Z"
    Then a turn marker exists for session "main" with:
      | key              | value          |
      | reason           | :launch-failed |
      | suspend-count    | 2              |
      | attention-posted | true           |
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value                                              |
      | comm    | :discord                                           |
      | target  | boiler-room                                        |
      | content | contains "launch-failed" and "Cannot run program"  |

  Scenario: history rides in the live prompt's envelope, so Claude Code runs one turn (isaac-hehh)
    Claude Code runs a model turn per stdin envelope. History in an envelope
    of its own cost a hidden extra request on every turn, whose reply was
    thrown away, and its old instructions read as live ones (found by Zane
    Lab, 2026-11-16: two result events per turn, one after the fix).
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | first   |
    When the user sends "one" on session "main"
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | second  |
    When the user sends "two" on session "main"
    Then the fake Claude Code received 1 stdin lines
    And the fake Claude Code received on stdin:
      | type | message.role | message.content                                                                               |
      | user | user         | #"(?s).*<conversation_history>.*User: one.*Assistant: first.*</conversation_history>.*two.*" |

  Scenario: a first turn is one plain envelope with no history block (isaac-hehh)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind | payload |
      | 1     | text | hi      |
    When the user sends "hello" on session "main"
    Then the fake Claude Code received 1 stdin lines
    And the fake Claude Code received on stdin:
      | type | message.role | message.content |
      | user | user         | hello           |

  Scenario: one request's usage counts once though two events carry it (isaac-hehh)
    With --include-partial-messages the real CLI reports a request's usage on
    its assistant event and again on the stream_event message_delta. Counting
    both logged two cycles and double tokens for a one-request turn. The
    figures are cumulative within a request, so the request counts once, at
    the largest value of each field.
    Given a fake Claude Code on the path scripted with:
      | cycle | kind        | payload                                                                                               |
      | 1     | tool_use    | {"name":"exec__run","input":{"command":"echo one"}}                                                   |
      | 1     | usage       | {"input_tokens":200,"output_tokens":3,"cache_read_input_tokens":50,"cache_creation_input_tokens":10}  |
      | 1     | delta_usage | {"input_tokens":200,"output_tokens":7,"cache_read_input_tokens":50,"cache_creation_input_tokens":10}  |
      | 2     | text        | done                                                                                                  |
      | 2     | usage       | {"input_tokens":260,"output_tokens":2,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}   |
      | 2     | delta_usage | {"input_tokens":260,"output_tokens":9,"cache_read_input_tokens":60,"cache_creation_input_tokens":0}   |
    When the user sends "run it" on session "main"
    Then the response is "done"
    And the log has entries matching:
      | event               | provider | cycles | input-tokens | cache-read-tokens | cache-write-tokens | output-tokens |
      | :claude/driver-exit | claude   | 2      | 460          | 110               | 10                 | 16            |

  Scenario: a reply streams in four chunks when the turn offers tools (isaac-ftrd)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind       | payload   |
      | 1     | text_delta | "Three "   |
      | 1     | text_delta | moorings,  |
      | 1     | text_delta | " all"    |
      | 1     | text_delta | " sound." |
    When the user sends "count the moorings" on session "main" via memory comm
    Then the response streams as "Three " "moorings," " all" " sound."
    And the memory comm has events matching:
      | event   | text       |
      | chatter | #"Three $" |
      | chatter | moorings,  |
      | chatter | #" all$"  |
      | chatter | #" sound\.$" |
      | reply   | Three moorings, all sound. |
    And the response is "Three moorings, all sound."
    And session "main" has transcript matching:
      | type    | message.role | message.content             |
      | message | assistant    | Three moorings, all sound. |
    And the fake Claude Code was invoked exactly once

  Scenario: a comm without streaming receives the complete reply once (isaac-ftrd)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind       | payload   |
      | 1     | text_delta | "Three " |
      | 1     | text_delta | moorings, |
      | 1     | text_delta | " all"  |
      | 1     | text_delta | " sound." |
    And the Claude Code provider does not stream turns with tools
    When the user sends "count the moorings" on session "main" via memory comm
    Then the memory comm receives one chatter event with text "Three moorings, all sound."
    And the memory comm receives one reply event with text "Three moorings, all sound."
    And session "main" has transcript matching:
      | type    | message.role | message.content             |
      | message | assistant    | Three moorings, all sound. |

  @wip
  Scenario: an aside before a tool call is stored once on the streaming path (isaac-ftrd)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                        |
      | 1     | text     | Checking.                                                      |
      | 1     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo hi"}} |
      | 2     | text     | Done.                                                          |
    When the user sends "check the gauge" on session "main" via memory comm
    Then the response is "Done."
    And the memory comm has events matching:
      | event | text      |
      | aside | Checking. |
      | reply | Done.     |
    And session "main" has 5 transcript entries
    And session "main" has transcript matching:
      | type    | message.role | message.content | message.content[0].text | message.content[1].name |
      | message | assistant    |                 | Checking.               | exec__run               |
      | message | assistant    | Done.           |                         |                         |
    And the memory comm receives one aside event with text "Checking."
    And the fake Claude Code was invoked exactly once

  Scenario: streaming sends one request and keeps its usage (isaac-ftrd)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind       | payload                                                                       |
      | 1     | text_delta | Hello                                                                         |
      | 1     | text_delta | world                                                                         |
      | 1     | usage      | {"input_tokens":3,"output_tokens":9,"cache_read_input_tokens":0,"cache_creation_input_tokens":0} |
    When the user sends "hello" on session "main"
    Then the response is "Helloworld"
    And the fake Claude Code was invoked exactly once
    And the fake Claude Code received 1 stdin lines
    And the log has entries matching:
      | event               | provider | cycles | output-tokens |
      | :claude/driver-exit | claude   | 1      | 9             |

  Scenario: a call to a name Claude Code does not know is logged as rejected, by the name the model used (isaac-yrua)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind              | payload                                                                                                                                                         |
      | 1     | rejected_tool_use | {"name":"exec__run","input":{"command":"echo longwave"},"error":"<tool_use_error>Error: No such tool available: exec__run</tool_use_error>"} |
      | 2     | text              | no shell here                                                                                                                                                   |
    When the user sends "run it" on session "main"
    Then the response is "no shell here"
    And the log has entries matching:
      | event                      | level | provider | tool      | reason        |
      | :claude/tool-call-rejected | :warn | claude   | exec__run | :unknown-tool |

  Scenario: a call with arguments Claude Code refuses is logged as rejected, with its prefix kept (isaac-yrua)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind              | payload                                                                                                                                                                             |
      | 1     | rejected_tool_use | {"name":"mcp__isaac__exec__run","input":{"cmd":"echo longwave"},"error":"<tool_use_error>InputValidationError: The required parameter `command` is missing</tool_use_error>"} |
      | 2     | text              | that did not work                                                                                                                                                                   |
    When the user sends "run it" on session "main"
    Then the response is "that did not work"
    And the log has entries matching:
      | event                      | level | provider | tool                  | reason         |
      | :claude/tool-call-rejected | :warn | claude   | mcp__isaac__exec__run | :invalid-input |

  Scenario: a call that reaches Isaac is not logged as rejected (isaac-yrua)
    Given a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                     |
      | 1     | tool_use | {"name":"exec__run","input":{"command":"exit 3"}} |
      | 2     | text     | it failed                                                   |
    When the user sends "run it" on session "main"
    Then the response is "it failed"
    And the log has no entries matching:
      | event                      |
      | :claude/tool-call-rejected |

  @wip
  Scenario: each thing said between tools is stored with its own call, and thinking is stored once (isaac-ihh2)
    Given the fake Claude Code reports tool calls only in its final result
    And a fake Claude Code on the path scripted with:
      | cycle | kind     | payload                                                         |
      | 1     | thinking | start with the bilge                                            |
      | 1     | text     | The bilge is dry.                                               |
      | 1     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo one"}} |
      | 2     | text     | The hatches are closed.                                         |
      | 2     | tool_use | {"name":"mcp__isaac__exec__run","input":{"command":"echo two"}} |
      | 3     | text     | All secure.                                                     |
    When the user sends "Check the ship" on session "main"
    Then the response is "All secure."
    And session "main" has 8 transcript entries
    And session "main" has transcript matching:
      | type      | message.role | message.content       | message.content[0].text | text                 |
      | message   | user         | #"(?s).*Check the.*"  |                         |                      |
      | reckoning |              |                       |                         | start with the bilge |
      | message   | assistant    |                       | The bilge is dry.       |                      |
      | message   | toolResult   | #"(?s).*one.*"        |                         |                      |
      | message   | assistant    |                       | The hatches are closed. |                      |
      | message   | toolResult   | #"(?s).*two.*"        |                         |                      |
      | message   | assistant    | All secure.           |                         |                      |
