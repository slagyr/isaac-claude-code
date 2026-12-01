(ns isaac.provider.claude-code.claude-driver-spec
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.foundation.cli.host :as host]
    [clojure.string :as str]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.tool-loop :as tool-loop]
    [isaac.agent.mcp.turns :as mcp-turns]
    [isaac.foundation.logger :as log]
    [isaac.provider.claude-code.api.claude-cli :as sut]
    [isaac.provider.claude-code.mcp-listener :as mcp-listener]
    [speclj.core :refer :all]))

(defn- ndjson [events]
  (str/join "\n" (map json/generate-string events)))

(defn- usage [input cache-read cache-write]
  {:input_tokens                input
   :output_tokens               4
   :cache_read_input_tokens     cache-read
   :cache_creation_input_tokens cache-write})

(defn- result-line [text u]
  {:type "result" :result text :usage u})

(defn- driven-turn! []
  (api/chat (sut/make "claude" {:command "claude"})
            {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
             :messages [{:role "user" :content "hi"}]}))

(defn- mode [file]
  (java.nio.file.attribute.PosixFilePermissions/toString
    (java.nio.file.Files/getPosixFilePermissions (.toPath file) (make-array java.nio.file.LinkOption 0))))

(describe "claude-cli LoopDriver"

  (before
    (sut/clear-stub!)
    (sut/clear-invocations!)
    (sut/clear-fake-cli!)
    (tool-loop/clear-provider-driver!))

  (after
    (sut/clear-stub!)
    (sut/clear-invocations!)
    (sut/clear-fake-cli!)
    (tool-loop/clear-provider-driver!))

  (it "drives one tool_use cycle then a text result through the drive tool-fn"
    (let [tool-runs (atom [])
          on-cycle  (atom [])]
      (sut/set-fake-cli!
        [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
         {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
         {:cycle 2 :kind "text" :payload "hi came back"}
         {:cycle 2 :kind "usage" :payload "{\"input_tokens\":260,\"cache_read_input_tokens\":60,\"cache_creation_input_tokens\":0}"}])
      (let [api    (sut/make "claude" {:command "claude" })
            result (tool-loop/run
                     (fn [req] (api/chat api req))
                     (fn [req _resp _tcs _trs] (:messages req))
                     {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]}
                     (fn [name args]
                       (swap! tool-runs conj [name args])
                       "hi\n")
                     {:api      api
                      :on-cycle (fn [phase n _] (swap! on-cycle conj [phase n]))})]
        (should= [["exec__run" {:command "echo hi"}]] @tool-runs)
        (should= 1 (count (sut/invocations)))
        (should= "hi came back" (get-in result [:response :content]))
        (let [u (get-in result [:response :usage])]
          (should= 320 (:prompt-tokens u)))
        (should= 580 (:prompt-tokens (:usage result)))
        (should= [[:start 1] [:end 1] [:start 2] [:end 2]] @on-cycle))))

  (it "names the first request as the gauge and keeps the last cycle on the response (isaac-6ef2)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
       {:cycle 2 :kind "text" :payload "hi came back"}
       {:cycle 2 :kind "usage" :payload "{\"input_tokens\":260,\"cache_read_input_tokens\":60,\"cache_creation_input_tokens\":0}"}
       {:cycle 2 :kind "result_usage" :payload "{\"input_tokens\":460,\"cache_read_input_tokens\":110,\"cache_creation_input_tokens\":10}"}])
    (let [api    (sut/make "claude" {:command "claude" })
          result (tool-loop/run
                   (fn [req] (api/chat api req))
                   (fn [req _resp _tcs _trs] (:messages req))
                   {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]}
                   (fn [_name _args] "hi\n")
                   {:api api})]
      (should= 320 (get-in result [:response :usage :prompt-tokens]))
      (should= 60 (get-in result [:response :usage :cache-read-tokens]))
      (should= 260 (:gauge-prompt-tokens result))
      (should= 580 (:prompt-tokens (:usage result)))))

  (it "does not take a result total above the window as the response or the gauge (isaac-6ef2)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "text" :payload "both done"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":1200}"}
       {:cycle 1 :kind "result_usage" :payload "{\"input_tokens\":802832}"}])
    (let [api    (sut/make "claude" {:command "claude" })
          result (tool-loop/run
                   (fn [req] (api/chat api req))
                   (fn [req _resp _tcs _trs] (:messages req))
                   {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "twice"}]}
                   (fn [_name _args] "ok")
                   {:api api})]
      (should= 1200 (get-in result [:response :usage :prompt-tokens]))
      (should= 1200 (:gauge-prompt-tokens result))
      (should= 1200 (:prompt-tokens (:usage result)))))

  (it "still folds cache into turn token-counts when the global driver was cleared after make"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
       {:cycle 2 :kind "text" :payload "hi came back"}
       {:cycle 2 :kind "usage" :payload "{\"input_tokens\":260,\"cache_read_input_tokens\":60,\"cache_creation_input_tokens\":0}"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (tool-loop/clear-provider-driver!)
      (let [result (tool-loop/run
                     (fn [req] (api/chat api req))
                     (fn [req _resp _tcs _trs] (:messages req))
                     {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]}
                     (fn [_name _args] "hi\n")
                     {:api api})]
        (should= 580 (:prompt-tokens (:usage result))))))

  (it "survives augment-provider remake that drops extra-args and command"
    (sut/set-stub!
      (constantly {:exit 0
                   :out  (json/generate-string {:type "result" :result "ok"})
                   :err  ""}))
    (sut/make "claude" {:command     "/custom/path/claude"
                       :api         "claude-cli"
                       :extra-args  ["--foo" "bar"]
                       })
    (let [api (sut/make "claude" {:session-key "main" :root "/tmp" :context-window 32768})]
      (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})
      (let [argv (:argv (first (sut/invocations)))]
        (should (:drives-tool-loop? (api/config api)))
        (should= "/custom/path/claude" (first argv))
        (should= "bar" (nth argv (inc (.indexOf argv "--foo")))))))

  (it "survives augment-provider remake that drops stream-non-tool-turns"
    (sut/make "claude" {:command                "claude"
                       :api                    "claude-cli"
                       :stream-non-tool-turns  true
                       })
    (let [api (sut/make "claude" {:session-key "main" :root "/tmp" :context-window 32768})]
      (should (:stream-non-tool-turns (api/config api)))
      (should (:drives-tool-loop? (api/config api)))))

  (it "survives augment-provider remake that drops stream-supports-tool-calls false"
    (sut/make "claude" {:command                     "claude"
                       :api                         "claude-cli"
                       :stream-supports-tool-calls  false
                       })
    (let [api (sut/make "claude" {:session-key "main" :root "/tmp" :context-window 32768})]
      (should= false (:stream-supports-tool-calls (api/config api)))
      (should (:drives-tool-loop? (api/config api)))))

  (it "emits thinking as :reasoning on stream chunks"
    (let [chunks (atom [])
          out    (ndjson [{:type  "content_block_delta"
                           :delta {:type "thinking_delta" :thinking "weighing the options"}}
                          {:type  "content_block_delta"
                           :delta {:text "here is my answer"}}
                          (result-line "here is my answer" (usage 10 0 0))])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (sut/chat-stream {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "think"}]}
                       (fn [chunk] (swap! chunks conj chunk))
                       "claude"
                       {:command "claude" :stream-non-tool-turns true})
      (should (some #(= "weighing the options" (:reasoning-delta %)) @chunks))
      (should (some #(= "here is my answer" (:text-delta %)) @chunks))))

  (it "logs that no title-generation CLI switch was found on a driven turn"
    (sut/set-stub!
      (constantly {:exit 0
                   :out  (ndjson [{:type "assistant"
                                   :message {:content [{:type "text" :text "ok"}]}}
                                  (result-line "ok" (usage 10 0 0))])
                   :err  ""}))
    (log/capture-logs
      (let [api   (sut/make "claude" {:command "claude" })
            _     (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})
            entry (first (filter #(= :claude/title-side-call (:event %)) @log/captured-logs))]
        (should-not-be-nil entry)
        (should= false (:found entry)))))

  (it "passes --verbose with stream-json on a driven turn"
    (sut/set-stub!
      (constantly {:exit 0
                   :out  (ndjson [{:type    "assistant"
                                   :message {:content [{:type "text" :text "ok"}]}}
                                  (result-line "ok" (usage 10 0 0))])
                   :err  ""}))
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})
      (let [argv (:argv (first (sut/invocations)))]
        (should= "stream-json" (nth argv (inc (.indexOf argv "--output-format"))))
        (should (<= 0 (.indexOf argv "--verbose"))))))

  (it "passes --verbose with stream-json on a streaming turn"
    (sut/set-stub!
      (constantly {:exit 0
                   :out  (ndjson [{:type "content_block_delta" :delta {:text "ok"}}
                                  (result-line "ok" (usage 10 0 0))])
                   :err  ""}))
    (sut/chat-stream {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]}
                     (fn [_])
                     "claude"
                     {:command "claude" :stream-non-tool-turns true})
    (let [argv (:argv (first (sut/invocations)))]
      (should= "stream-json" (nth argv (inc (.indexOf argv "--output-format"))))
      (should (<= 0 (.indexOf argv "--verbose")))))

  (it "fake CLI rejects stream-json without --verbose the way the real CLI does"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "ok"}])
    (let [result (#'sut/simulate-fake-cli! ["claude" "--print" "--output-format" "stream-json"] "hi")]
      (should= 1 (:exit result))
      (should (str/includes? (:err result) "When using --print, --output-format=stream-json requires --verbose"))
      (should= "" (:out result))))

  (it "assembles the reply from stream_event content_block_delta text_delta chunks and logs driver-exit"
    (let [out (ndjson [{:type  "stream_event"
                        :event {:type  "content_block_delta"
                                :delta {:type "text_delta" :text "po"}}}
                       {:type  "stream_event"
                        :event {:type  "content_block_delta"
                                :delta {:type "text_delta" :text "ng"}}}
                       {:type    "message"
                        :message {:role    "assistant"
                                  :content [{:type "text" :text "pong"}]}}
                       {:type        "result"
                        :is_error    false
                        :stop_reason "end_turn"
                        :usage       (usage 2 3289 5473)}])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (log/capture-logs
        (let [api      (sut/make "claude" {:command "claude" })
              res      (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "Reply with exactly: pong"}]})
              exit-log (first (filter #(= :claude/driver-exit (:event %)) @log/captured-logs))]
          (should= "pong" (:content res))
          (should= 8764 (:prompt-tokens (:usage res)))
          (should= 3289 (:cache-read-tokens (:usage res)))
          (should= 5473 (:cache-write-tokens (:usage res)))
          (should-not-be-nil exit-log)
          (should= "claude" (:provider exit-log))
          (should= 0 (:exit-code exit-log))
          (should= true (:result-event exit-log))))))

  (it "fake CLI emits stream_event text_delta shapes for kind text_delta"
    (sut/set-fake-cli! [{:cycle 1 :kind "text_delta" :payload "po"}
                        {:cycle 1 :kind "text_delta" :payload "ng"}
                        {:cycle 1 :kind "usage" :payload "{\"input_tokens\":2,\"cache_read_input_tokens\":3289,\"cache_creation_input_tokens\":5473}"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "hi"}})
          result (#'sut/simulate-fake-cli! ["claude" "--print" "--output-format" "stream-json" "--verbose"] envelope)
          events (map #(json/parse-string % true) (str/split-lines (:out result)))]
      (should= 0 (:exit result))
      (should (some #(= "stream_event" (:type %)) events))
      (should (some #(= "text_delta" (get-in % [:event :delta :type])) events))
      (should (some #(= "message" (:type %)) events))
      (should (some #(= "result" (:type %)) events))
      (should= false (:is_error (last (filter #(= "result" (:type %)) events))))))

  (it "fake CLI emits an is_error result for kind error_result"
    (sut/set-fake-cli! [{:cycle 1 :kind "error_result" :payload "MCP server \"isaac\" failed to connect"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "hi"}})
          result (#'sut/simulate-fake-cli! ["claude" "--print" "--output-format" "stream-json" "--verbose"] envelope)
          events (map #(json/parse-string % true) (str/split-lines (:out result)))
          result-evt (last (filter #(= "result" (:type %)) events))]
      (should= true (:is_error result-evt))
      (should (str/includes? (str (:result result-evt)) "failed to connect"))))

  (it "answers a session limit after cycles with rate-limited weather, not a fence fallback (isaac-2sxf)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
       {:cycle 2 :kind "error_result" :payload "You've hit your session limit · resets 4:40pm (America/Phoenix)"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})]
        (should= :rate-limited (:error response))
        (should= true (:unavailable? response))
        (should= :wall (:reason response))
        (should (str/includes? (str (:message response)) "session limit"))
        (should (str/includes? (str (:message response)) "4:40pm"))
        (should-be-nil (:content response))
        (should= 1 (count (sut/invocations)))
        (should= [] (filterv #(= :claude/driver-fallback (:event %)) @log/captured-logs)))))

  (it "answers a session limit on the first invocation with weather, no cycles run (isaac-2sxf)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "error_result" :payload "You've hit your session limit · resets 4:40pm (America/Phoenix)"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})]
        (should= :rate-limited (:error response))
        (should= :wall (:reason response))
        (should= 1 (count (sut/invocations)))
        (should= [] (filterv #(= :claude/driver-fallback (:event %)) @log/captured-logs)))))

  (it "answers an expired OAuth session with auth weather, not a fence fallback (isaac-2sxf)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "error_result" :payload "Failed to authenticate: OAuth session expired"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})]
        (should= :auth-failed (:error response))
        (should= true (:unavailable? response))
        (should= :auth (:reason response))
        (should= 1 (count (sut/invocations)))
        (should= [] (filterv #(= :claude/driver-fallback (:event %)) @log/captured-logs)))))

  (it "carries the completed cycles' usage on the weather response (isaac-ewxh)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"one\"}}"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"output_tokens\":7,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
       {:cycle 2 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"two\"}}"}
       {:cycle 2 :kind "usage" :payload "{\"input_tokens\":260,\"output_tokens\":7,\"cache_read_input_tokens\":60,\"cache_creation_input_tokens\":0}"}
       {:cycle 3 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"three\"}}"}
       {:cycle 3 :kind "usage" :payload "{\"input_tokens\":300,\"output_tokens\":7,\"cache_read_input_tokens\":70,\"cache_creation_input_tokens\":0}"}
       {:cycle 4 :kind "error_result" :payload "You've hit your session limit · resets 4:40pm (America/Phoenix)"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})
            exit-log (first (filter #(= :claude/driver-exit (:event %)) @log/captured-logs))]
        (should= :rate-limited (:error response))
        (should= [260 320 370] (mapv :prompt-tokens (:cycle-usages response)))
        (should= {:prompt-tokens      950
                  :output-tokens      21
                  :cache-read-tokens  180
                  :cache-write-tokens 10}
                 (:usage response))
        (should= 3 (:cycles exit-log))
        (should= 760 (:input-tokens exit-log))
        (should= 180 (:cache-read-tokens exit-log))
        (should= 10 (:cache-write-tokens exit-log))
        (should= 21 (:output-tokens exit-log)))))

  (it "reports the per-turn sums on driver-exit for a clean driven turn (isaac-ewxh)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"one\"}}"}
       {:cycle 1 :kind "usage" :payload "{\"input_tokens\":200,\"output_tokens\":7,\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":10}"}
       {:cycle 2 :kind "text" :payload "done"}
       {:cycle 2 :kind "usage" :payload "{\"input_tokens\":260,\"output_tokens\":9,\"cache_read_input_tokens\":60,\"cache_creation_input_tokens\":0}"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            _        (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})
            exit-log (first (filter #(= :claude/driver-exit (:event %)) @log/captured-logs))]
        (should= 2 (:cycles exit-log))
        (should= 460 (:input-tokens exit-log))
        (should= 110 (:cache-read-tokens exit-log))
        (should= 10 (:cache-write-tokens exit-log))
        (should= 16 (:output-tokens exit-log)))))

  (it "reads the limit only from the CLI's own error signal, never the transcript (isaac-benp)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "text" :payload "the log says: You've hit your session limit"}])
    (let [api      (sut/make "claude" {:command "claude" })
          response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})]
      (should-be-nil (:error response))
      (should= "the log says: You've hit your session limit" (:content response))))

  (it "returns the reply when the transcript says Not logged in and the CLI exited clean (isaac-benp)"
    (sut/set-fake-cli!
      [{:cycle 1 :kind "text" :payload "The docs say: Not logged in · Please run /login"}])
    (let [api      (sut/make "claude" {:command "claude" })
          response (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "go"}]})]
      (should-be-nil (:error response))
      (should-be-nil (:unavailable? response))
      (should= "The docs say: Not logged in · Please run /login" (:content response))))

  (it "emits stream-json user envelopes on stdin, never bare role/content lines"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "second"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model    "sonnet"
                     :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "one"}
                                {:role "assistant" :content "first"}
                                {:role "user" :content "two"}]})
      (let [in     (:in (first (sut/invocations)))
            lines  (str/split-lines in)
            parsed (map #(json/parse-string % true) lines)]
        (should= 1 (count parsed))
        (doseq [evt parsed]
          (should= "user" (:type evt))
          (should= "user" (get-in evt [:message :role])))
        (should-not (some #(and (contains? % :role) (not (contains? % :type))) parsed)))))

  (it "sends history and the live prompt as one envelope, so Claude Code runs one turn, not two"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "second"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model    "sonnet"
                     :tools    [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "system" :content "be brief"}
                                {:role "user" :content "one"}
                                {:role "assistant" :content "first"}
                                {:role "user" :content "two"}]})
      (let [lines   (str/split-lines (:in (first (sut/invocations))))
            content (get-in (json/parse-string (first lines) true) [:message :content])]
        (should= 1 (count lines))
        (should (string? content))
        (should (re-find #"(?s)<conversation_history>.*User: one.*Assistant: first.*</conversation_history>.*two" content))
        (should-not (re-find #"be brief" content)))))

  (it "sends a first turn as one plain-text envelope with no history block"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "hi"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model    "sonnet"
                     :tools    [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hello"}]})
      (let [lines (str/split-lines (:in (first (sut/invocations))))]
        (should= 1 (count lines))
        (should= "hello" (get-in (json/parse-string (first lines) true) [:message :content])))))

  (it "counts each API request once though message_start, assistant and message_delta all carry its usage"
    (let [u   (fn [in cr cw out] {:input_tokens in :cache_read_input_tokens cr
                                  :cache_creation_input_tokens cw :output_tokens out})
          out (ndjson [{:type "stream_event" :event {:type "message_start" :message {:id "msg_A" :usage (u 3 100 20 1)}}}
                       {:type "assistant" :message {:id "msg_A" :role "assistant" :usage (u 3 100 20 1)
                                                    :content [{:type "text" :text "let me look"}]}}
                       {:type "assistant" :message {:id "msg_A" :role "assistant" :usage (u 3 100 20 1)
                                                    :content [{:type "tool_use" :id "t1" :name "mcp__isaac__exec__run"
                                                               :input {:command "ls"}}]}}
                       {:type "stream_event" :event {:type "message_delta" :usage (u 3 100 20 30)}}
                       {:type "stream_event" :event {:type "message_start" :message {:id "msg_B" :usage (u 5 150 0 1)}}}
                       {:type "assistant" :message {:id "msg_B" :role "assistant" :usage (u 5 150 0 1)
                                                    :content [{:type "text" :text "done"}]}}
                       {:type "stream_event" :event {:type "message_delta" :usage (u 5 150 0 12)}}
                       {:type "result" :is_error false :stop_reason "end_turn" :result "done"
                        :usage (u 8 250 20 42)}])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (log/capture-logs
        (let [api      (sut/make "claude" {:command "claude" })
              _        (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                                      :messages [{:role "user" :content "go"}]})
              exit-log (first (filter #(= :claude/driver-exit (:event %)) @log/captured-logs))]
          (should= 2 (:cycles exit-log))
          (should= 8 (:input-tokens exit-log))
          (should= 250 (:cache-read-tokens exit-log))
          (should= 20 (:cache-write-tokens exit-log))
          (should= 42 (:output-tokens exit-log))))))

  (it "fake CLI emits nothing when stdin has a bare role/content line"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "ok"}])
    (let [bare   (json/generate-string {:role "user" :content "hi"})
          result (#'sut/simulate-fake-cli!
                   ["claude" "--print" "--output-format" "stream-json" "--verbose"]
                   bare)]
      (should= 0 (:exit result))
      (should= "" (:out result))))

  (it "fake CLI refuses tool_use rows when driven without --mcp-config"
    (sut/set-fake-cli! [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
                        {:cycle 1 :kind "text" :payload "should not emit"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "run it"}})
          result   (#'sut/simulate-fake-cli!
                     ["claude" "--print" "--output-format" "stream-json" "--verbose" "--input-format" "stream-json"]
                     envelope)
          events   (if (str/blank? (:out result))
                     []
                     (map #(json/parse-string % true) (str/split-lines (:out result))))]
      (should-not (some (fn [evt]
                          (some #(= "tool_use" (:type %))
                                (or (get-in evt [:message :content]) [])))
                        events))))

  (it "passes --mcp-config naming an HTTP server at this turn's own listener, bearer in the header, no command"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "ok"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})
      (let [invocation (first (sut/invocations))
            argv       (:argv invocation)
            idx        (.indexOf argv "--mcp-config")
            path       (when (<= 0 idx) (nth argv (inc idx)))
            saved      (sut/last-mcp-config)
            server     (get-in saved [:body :mcpServers :isaac])
            auth       (get-in server [:headers :Authorization])]
        (should (<= 0 idx))
        (should (re-find #"\.json$" (str path)))
        (should= "http" (:type server))
        (should-be-nil (:command server))
        (should-be-nil (:args server))
        (should (re-find #"^http://127\.0\.0\.1:\d+$" (str (:url server))))
        (should (re-find #"^Bearer [0-9a-f-]{36}$" (str auth))))))

  (it "stops the listener and clears the registry when the driven turn ends"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "ok"}])
    (let [stopped (atom [])
          cleared (atom [])]
      (with-redefs [mcp-listener/start! (fn [_] {:url "http://127.0.0.1:7000" :nonce "reef"})
                    mcp-listener/stop!  #(swap! stopped conj %)
                    mcp-turns/clear!    #(swap! cleared conj %)]
        (let [api (sut/make "claude" {:command "claude" })]
          (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})))
      (should= 1 (count @stopped))
      (should= @stopped @cleared)))

  (context "private MCP config lifetime"
    (it "uses a 0600 file in a distinct 0700 directory while running and removes it after reply"
      (let [seen (atom nil)]
        (sut/set-stub! (fn [inv]
                         (let [file (java.io.File. (nth (:argv inv) (inc (.indexOf (:argv inv) "--mcp-config"))))]
                           (reset! seen {:path file :file-mode (mode file) :dir-mode (mode (.getParentFile file))
                                         :parent (.getCanonicalPath (.getParentFile file))}))
                         {:exit 0 :out (ndjson [{:type "result" :result "ok"}]) :err ""}))
        (driven-turn!)
        (should= "rw-------" (:file-mode @seen))
        (should= "rwx------" (:dir-mode @seen))
        (should-not= (.getCanonicalPath (java.io.File. (System/getProperty "java.io.tmpdir"))) (:parent @seen))
        (should-not (.exists (:path @seen)))))

    (it "removes config after process error, exception, and cancellation"
      (doseq [outcome [:error :exception :cancel]]
        (let [path (atom nil)]
          (sut/set-stub! (fn [inv]
                           (reset! path (java.io.File. (nth (:argv inv) (inc (.indexOf (:argv inv) "--mcp-config")))))
                           (case outcome
                             :exception (throw (java.io.IOException. "no claude"))
                             :cancel (do (bridge-cancel/cancel! "mcp-spec") {:exit 143 :out "" :err ""})
                             {:exit 1 :out "" :err "error"})))
          (when (= outcome :cancel) (bridge-cancel/begin-turn! "mcp-spec"))
          (try (driven-turn!) (finally (bridge-cancel/clear!)))
          (should-not (.exists @path)))))

    (it "stops the listener and removes a partial file if writing fails"
      (let [stopped (atom [])
            path    (atom nil)]
        (with-redefs [mcp-listener/start! (fn [_] {:url "http://127.0.0.1:7000" :nonce "reef"})
                      mcp-listener/stop! #(swap! stopped conj %)
                      spit (fn [file & _]
                             (reset! path (java.io.File. file))
                             (throw (java.io.IOException. "disk full")))]
          (driven-turn!))
        (should= 1 (count @stopped))
        (should-not (.exists @path))))

    (it "removes two in-flight configs on SIGTERM in a real JVM without module factory wiring"
      (let [deps    (edn/read-string (slurp "deps.edn"))
            config  (pr-str {:paths ["src"] :deps (merge (:deps deps) (get-in deps [:aliases :spec :extra-deps]))})
            process (.start (ProcessBuilder. ["clojure" "-Sdeps" config "-M" "-e"
                                              (slurp "test-resources/mcp_shutdown.clj")]))
            paths   (try
                      (let [reader (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream process)))
                            a (.readLine reader)
                            b (.readLine reader)]
                        (when (and a b (str/starts-with? a "/") (str/starts-with? b "/"))
                          [(java.io.File. a) (java.io.File. b)]))
                      (finally (.destroy process)
                               (when-not (.waitFor process 10 java.util.concurrent.TimeUnit/SECONDS)
                                 (.destroyForcibly process))))]
        (should= 2 (count paths))
        (doseq [file paths]
          (should-not (.exists file)))
        (should-not (.exists (.getParentFile (first paths))))))

    (it "registers cleanup on the process host even when a turn has an embedded host"
      (let [hooks (atom [])
            path (atom nil)]
        (some-> @@#'sut/mcp-config-dir* java.nio.file.Files/deleteIfExists)
        (reset! @#'sut/mcp-config-dir* nil)
        (reset! @#'sut/shutdown-cleanup-registered?* false)
        (with-redefs [host/on-shutdown! (fn [f] (swap! hooks conj [host/*host* f]))]
          (binding [host/*host* (host/embedded-host {})]
            (sut/set-stub! (fn [inv]
                             (reset! path (java.io.File. (nth (:argv inv) (inc (.indexOf (:argv inv) "--mcp-config")))))
                             ((second (first @hooks)))
                             {:exit 1 :out "" :err ""}))
            (driven-turn!)))
        (reset! @#'sut/shutdown-cleanup-registered?* false)
        (should= 1 (count @hooks))
        (should (identical? host/process-host (ffirst @hooks)))
        (should-not (.exists @path)))))

  (it "omits the tool protocol contract from --system-prompt on a driven turn"
    (sut/set-fake-cli! [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
                        {:cycle 1 :kind "text" :payload "hi came back"}])
    (let [api (sut/make "claude" {:command "claude" })]
      (api/chat api {:model    "sonnet"
                     :messages [{:role "user" :content "run it"}]
                     :tools    [{:type "function" :function {:name "exec__run"}}]})
      (let [argv   (:argv (first (sut/invocations)))
            idx    (.indexOf argv "--system-prompt")
            system (when (<= 0 idx) (nth argv (inc idx)))]
        (should-not (str/includes? (str system) "<tool_call>"))
        (should-not (re-find #"<tool_call>" (str system)))
        (should-not (re-find #"tool_call>" (str system))))))

  (it "fake CLI emits a system init event for kind mcp_status"
    (sut/set-fake-cli! [{:cycle 1 :kind "mcp_status" :payload "{\"mcp_servers\":[{\"name\":\"isaac\",\"status\":\"failed\"}],\"tools\":[]}"}
                        {:cycle 1 :kind "text" :payload "I have no tools"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "hi"}})
          result   (#'sut/simulate-fake-cli!
                     ["claude" "--print" "--output-format" "stream-json" "--verbose" "--mcp-config" "/tmp/x.json"]
                     envelope)
          events   (map #(json/parse-string % true) (str/split-lines (:out result)))
          init     (first (filter #(= "init" (:subtype %)) events))]
      (should= "system" (:type init))
      (should= "failed" (:status (first (:mcp_servers init))))
      (should= [] (:tools init))))

  (it "logs mcp-status and stays on the driven path when isaac is connected with tools"
    (sut/set-fake-cli! [{:cycle 1 :kind "mcp_status" :payload "{\"mcp_servers\":[{\"name\":\"isaac\",\"status\":\"connected\"}],\"tools\":[\"exec__run\"]}"}
                        {:cycle 1 :kind "text" :payload "ok"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            res      (api/chat api {:model    "sonnet"
                                    :messages [{:role "user" :content "run it"}]
                                    :tools    [{:type "function" :function {:name "exec__run"}}]})
            status   (first (filter #(= :claude/mcp-status (:event %)) @log/captured-logs))
            fallback (first (filter #(= :claude/driver-fallback (:event %)) @log/captured-logs))]
        (should= "ok" (:content res))
        (should-not-be-nil status)
        (should= 1 (:tools status))
        (should (re-find #"(?s).*isaac.*connected.*" (str (:servers status))))
        (should-be-nil fallback)
        (should= 1 (count (sut/invocations))))))

  (it "ignores configured server endpoints and tokens"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "ok"}])
    (let [api (sut/make "claude" {:command        "claude"

                                  :mcp-server-url "http://127.0.0.1:9000"
                                  :mcp-token      "harbor-secret"})]
      (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "hi"}]})
      (let [server (get-in (sut/last-mcp-config) [:body :mcpServers :isaac])
            combo  (pr-str server)]
        (should-not (str/includes? combo "9000"))
        (should-not (str/includes? combo "harbor-secret")))))

  (it "does not fall back when init reports isaac pending with zero tools"
    (sut/set-fake-cli! [{:cycle 1 :kind "mcp_status" :payload "{\"mcp_servers\":[{\"name\":\"isaac\",\"status\":\"pending\"}],\"tools\":[]}"}
                        {:cycle 1 :kind "tool_use" :payload "{\"name\":\"exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
                        {:cycle 1 :kind "text" :payload "hi came back"}])
    (log/capture-logs
      (let [api      (sut/make "claude" {:command "claude" })
            res      (api/chat api {:model    "sonnet"
                                    :messages [{:role "user" :content "run it"}]
                                    :tools    [{:type "function" :function {:name "exec__run"}}]})
            status   (first (filter #(= :claude/mcp-status (:event %)) @log/captured-logs))
            fallback (first (filter #(= :claude/driver-fallback (:event %)) @log/captured-logs))]
        (should= "hi came back" (:content res))
        (should-not-be-nil status)
        (should (re-find #"(?s).*isaac.*pending.*" (str (:servers status))))
        (should-be-nil fallback)
        (should= 1 (count (sut/invocations)))
        (should (seq (:tool-calls res))))))

  (it "maps mcp__isaac__ tool names to isaac names and does not re-dispatch tool-fn"
    (let [tool-runs (atom [])
          out       (ndjson [{:type    "assistant"
                              :message {:content [{:type  "tool_use"
                                                   :id    "call_1"
                                                   :name  "mcp__isaac__exec__run"
                                                   :input {:command "echo hi"}}]}}
                             {:type    "assistant"
                              :message {:content [{:type "text" :text "hi came back"}]}}
                             (result-line "hi came back" (usage 260 60 0))])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (let [api    (sut/make "claude" {:command "claude" })
            result (tool-loop/run
                     (fn [req] (api/chat api req))
                     (fn [req _resp _tcs _trs] (:messages req))
                     {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]}
                     (fn [name args]
                       (swap! tool-runs conj [name args])
                       "hi\n")
                     {:api api})]
        (should= [] @tool-runs)
        (should= 1 (count (sut/invocations)))
        (should= "hi came back" (get-in result [:response :content]))
        (should= "exec__run" (:name (first (:tool-calls result)))))))

  (it "assembles the reply from text_delta chunks once when the trailing message repeats them"
    (let [out (ndjson [{:type  "stream_event"
                        :event {:type  "content_block_delta"
                                :delta {:type "text_delta" :text "mcp-loop"}}}
                       {:type  "stream_event"
                        :event {:type  "content_block_delta"
                                :delta {:type "text_delta" :text "-ok"}}}
                       {:type    "assistant"
                        :message {:content [{:type "text" :text "mcp-loop-ok"}]}}
                       (result-line "mcp-loop-ok" (usage 2 0 0))])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (let [api (sut/make "claude" {:command "claude" })
            res (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "ping"}]})]
        (should= "mcp-loop-ok" (:content res)))))

  (it "uses the result event's text once when deltas, the assistant message, and result all carry it"
    (let [out (ndjson [{:type  "stream_event"
                        :event {:type  "content_block_delta"
                                :delta {:type "text_delta" :text "WRONG"}}}
                       {:type    "assistant"
                        :message {:content [{:type "text" :text "ALSO-WRONG"}]}}
                       (result-line "mcp-loop-ok" (usage 2 0 0))])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (let [api (sut/make "claude" {:command "claude" })
            res (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "ping"}]})]
        (should= "mcp-loop-ok" (:content res)))))

  (it "fake CLI emits deltas, an assistant message, and a result_text event for the same reply"
    (sut/set-fake-cli! [{:cycle 1 :kind "text_delta" :payload "mcp-loop"}
                        {:cycle 1 :kind "text_delta" :payload "-ok"}
                        {:cycle 1 :kind "text" :payload "mcp-loop-ok"}
                        {:cycle 1 :kind "result_text" :payload "mcp-loop-ok"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "ping"}})
          result   (#'sut/simulate-fake-cli!
                     ["claude" "--print" "--output-format" "stream-json" "--verbose"]
                     envelope)
          events   (map #(json/parse-string % true) (str/split-lines (:out result)))
          deltas   (filter #(= "stream_event" (:type %)) events)
          msgs     (filter #(= "assistant" (:type %)) events)
          results  (filter #(= "result" (:type %)) events)]
      (should= 2 (count deltas))
      (should= 1 (count msgs))
      (should= "mcp-loop-ok" (get-in (first msgs) [:message :content 0 :text]))
      (should= 1 (count results))
      (should= "mcp-loop-ok" (:result (last results)))
      (let [api (sut/make "claude" {:command "claude" })
            res (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "ping"}]})]
        (should= "mcp-loop-ok" (:content res)))))

  (it "logs rejected tool calls without arguments or CLI error text (isaac-yrua)"
    (sut/set-fake-cli! [{:cycle 1 :kind "rejected_tool_use"
                         :payload "{\"name\":\"mcp__isaac__exec__run\",\"input\":{\"command\":\"private-argument\"},\"error\":\"InputValidationError: private-error\"}"}
                        {:cycle 2 :kind "text" :payload "no shell"}])
    (log/capture-logs
      (let [res (driven-turn!)
            entries (filter #(= :claude/tool-call-rejected (:event %)) @log/captured-logs)]
        (should= "no shell" (:content res))
        (should= 1 (count entries))
        (should= {:event :claude/tool-call-rejected :level :warn :provider "claude"
                  :tool "mcp__isaac__exec__run" :reason :invalid-input}
                 (select-keys (first entries) [:event :level :provider :tool :reason]))
        (should-not (str/includes? (pr-str entries) "private-argument"))
        (should-not (str/includes? (pr-str entries) "private-error")))))

  (it "does not misclassify an MCP tool error as a CLI rejection (isaac-yrua)"
    (sut/set-stub! (constantly {:exit 0 :out (ndjson
      [{:type "assistant" :message {:content [{:type "tool_use" :id "used-1"
                                                 :name "mcp__isaac__exec__run" :input {:command "exit 3"}}]}}
       {:type "user" :message {:content [{:type "tool_result" :tool_use_id "used-1"
                                            :is_error true :content "Error: exit 3"}]}}
       {:type "result" :result "it failed"}]) :err ""}))
    (let [seen (atom [])]
      (with-redefs [mcp-listener/start! (fn [turn-id]
                                          (isaac.provider.claude-code.mcp-route/dispatch
                                            turn-id (json/generate-string
                                              {:method "tools/call" :id 1
                                               :params {:name "exec__run" :arguments {:command "exit 3"}
                                                        :_meta {"claudecode/toolUseId" "used-1"}}}))
                                          {:url "http://127.0.0.1:1" :nonce "test"})]
        (log/capture-logs
          (let [api (sut/make "claude" {:command "claude" :tool-fn (fn [name args]
                                                                       (swap! seen conj [name args])
                                                                       "Error: exit 3")})]
            (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                           :messages [{:role "user" :content "run it"}]})
            (should= 1 (count @seen))
            (should= [] (filterv #(= :claude/tool-call-rejected (:event %)) @log/captured-logs)))))))

  (it "fake CLI emits every scripted cycle in one process with a single result event"
    (sut/set-fake-cli! [{:cycle 1 :kind "tool_use" :payload "{\"name\":\"mcp__isaac__exec__run\",\"input\":{\"command\":\"echo one\"}}"}
                        {:cycle 2 :kind "tool_use" :payload "{\"name\":\"mcp__isaac__exec__run\",\"input\":{\"command\":\"echo two\"}}"}
                        {:cycle 3 :kind "text" :payload "both done"}])
    (let [envelope (json/generate-string {:type "user" :message {:role "user" :content "twice"}})
          result   (#'sut/simulate-fake-cli!
                     ["claude" "--print" "--output-format" "stream-json" "--verbose" "--mcp-config" "/tmp/x.json"]
                     envelope)
          events   (map #(json/parse-string % true) (str/split-lines (:out result)))
          tools    (filter (fn [evt]
                             (some #(= "tool_use" (:type %))
                                   (or (get-in evt [:message :content]) [])))
                           events)
          results  (filter #(= "result" (:type %)) events)]
      (should= 0 (:exit result))
      (should= 2 (count tools))
      (should= "mcp__isaac__exec__run" (get-in (first tools) [:message :content 0 :name]))
      (should= 1 (count results))
      (should= "both done" (:result (last results)))))

  (it "keeps pre-tool text off the reply so the drive can treat it as an aside"
    (let [out (ndjson [{:type    "assistant"
                        :message {:content [{:type "text" :text "OK"}
                                            {:type  "tool_use"
                                             :id    "call_1"
                                             :name  "mcp__isaac__exec__run"
                                             :input {:command "echo hi"}}]}}
                       {:type    "assistant"
                        :message {:content [{:type "text" :text "hi came back"}]}}
                       (result-line "hi came back" (usage 260 60 0))])]
      (sut/set-stub! (constantly {:exit 0 :out out :err ""}))
      (let [api (sut/make "claude" {:command "claude" })
            res (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]})]
        (should= "hi came back" (:content res))
        (should= "exec__run" (:name (first (:tool-calls res))))))

  (it "fake CLI keeps cycle-1 chatter as :asides and cycle-2 text as the reply"
    (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "OK"}
                        {:cycle 1 :kind "tool_use" :payload "{\"name\":\"mcp__isaac__exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
                        {:cycle 2 :kind "text" :payload "hi came back"}])
    (let [api (sut/make "claude" {:command "claude" })
          res (api/chat api {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]})]
      (should= "hi came back" (:content res))
      (should= ["OK"] (:asides res))
      (should= "exec__run" (:name (first (:tool-calls res))))))

  (it "fires the tool-cycle end with aside text before tool-fn, then the reply"
    (let [cycles (atom [])]
      (sut/set-fake-cli! [{:cycle 1 :kind "text" :payload "OK"}
                          {:cycle 1 :kind "tool_use" :payload "{\"name\":\"mcp__isaac__exec__run\",\"input\":{\"command\":\"echo hi\"}}"}
                          {:cycle 2 :kind "text" :payload "hi came back"}])
      (let [api    (sut/make "claude" {:command "claude" })
            result (tool-loop/run
                     (fn [req] (api/chat api req))
                     (fn [req _resp _tcs _trs] (:messages req))
                     {:model "sonnet" :tools [{:type "function" :function {:name "exec__run"}}]
                     :messages [{:role "user" :content "run it"}]}
                     (fn [_name _args]
                       (swap! cycles conj {:phase :tool})
                       "hi\n")
                     {:api      api
                      :on-cycle (fn [phase n payload]
                                  (swap! cycles conj {:phase   phase
                                                      :n       n
                                                      :content (get-in payload [:message :content])
                                                      :tools   (mapv :name (or (:tool-calls payload) []))}))})]
        (should= "hi came back" (get-in result [:response :content]))
        (should= [{:phase :start :n 1 :content nil :tools []}
                  {:phase :end :n 1 :content "OK" :tools ["exec__run"]}
                  {:phase :tool}
                  {:phase :start :n 2 :content nil :tools []}
                  {:phase :end :n 2 :content "hi came back" :tools []}]
                 @cycles)))))
  )
