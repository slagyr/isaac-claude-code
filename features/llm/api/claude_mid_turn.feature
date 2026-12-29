Feature: A message sent while Claude Code works joins the running turn
  Claude Code runs the whole tool loop in one process, so Isaac hands it a
  mid-turn message on stdin while it works. Claude Code reads the message
  after the tool that is running, or, when it is already writing its answer,
  straight after that answer. It confirms each message it reads, and the
  message goes into the transcript at that point (isaac-vsed).

  Checked against the real CLI (2.1.358, 2026-12-29): "stop, do this instead"
  skipped the commands that were left, and an extra request was answered at
  the end.

  Background:
    Given an Isaac root at "target/test-state"
    And config:
      | key        | value  |
      | log.output | memory |
    And the isaac EDN file "config/providers/claude-code.edn" exists with:
      | path    | value  |
      | command | claude |
    And the isaac EDN file "config/models/sub-sonnet.edn" exists with:
      | path     | value       |
      | model    | sonnet      |
      | provider | claude-code |
    And the isaac EDN file "config/crew/thinker.edn" exists with:
      | path  | value       |
      | model | sub-sonnet  |
      | soul  | Think hard. |
    And the crew "thinker" allows tools: "exec/run"
    And the following sessions exist:
      | name | crew    |
      | main | thinker |

  @wip
  Scenario: a message sent while a tool runs reaches Claude before its next step
    Given a fake Claude Code on the path scripted with:
      | cycle | kind              | payload                                                     |
      | 1     | tool_use          | {"name":"exec__run","input":{"command":"echo hull primed"}} |
      | 1     | waits_for_message |                                                             |
      | 2     | text              | Painting the mast.                                          |
    When the user sends "paint the hull red" on session "main" without waiting via memory comm
    Then within 5 seconds session "main" has transcript matching:
      | type       | message.content |
      | toolResult | #"hull primed"  |
    When the user sends "stop, paint the mast instead" on session "main" without waiting via memory comm
    And the turns on session "main" finish
    Then the fake Claude Code was invoked exactly once
    And the fake Claude Code received on stdin:
      | type | message.role | message.content                                                          |
      | user | user         | paint the hull red                                                       |
      | user | user         | #"(?s).*arrived during this turn.*stop, paint the mast instead.*" |
    And session "main" has transcript matching:
      | type       | message.role | message.content              |
      | message    | user         | paint the hull red           |
      | toolResult |              | #"hull primed"               |
      | message    | user         | stop, paint the mast instead |
      | message    | assistant    | Painting the mast.           |
    And the latest turn on session "main" matches:
      | key   | value                        |
      | input | stop, paint the mast instead |
      | state | absorbed                     |

  @wip
  Scenario: a message sent while Claude writes its answer is answered in the same turn
    Given a fake Claude Code on the path scripted with:
      | cycle | kind              | payload     |
      | 1     | text              | Red it is.  |
      | 1     | waits_for_message |             |
      | 2     | text              | Blue, then. |
    When the user sends "red" on session "main" without waiting via memory comm
    Then within 5 seconds session "main" has transcript matching:
      | type    | message.role | message.content |
      | message | user         | red             |
    When the user sends "wait no, blue" on session "main" without waiting via memory comm
    And the turns on session "main" finish
    Then the fake Claude Code was invoked exactly once
    And session "main" has transcript matching:
      | type    | message.role | message.content |
      | message | user         | red             |
      | message | assistant    | Red it is.      |
      | message | user         | wait no, blue   |
      | message | assistant    | Blue, then.     |
    And the latest turn on session "main" matches:
      | key   | value         |
      | input | wait no, blue |
      | state | absorbed      |
