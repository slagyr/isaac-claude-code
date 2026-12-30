(ns isaac.provider.claude-code.simultaneous-turns-spec
  "Turns that start together each keep their own tool function (isaac-cl9t).
   Each turn waits for the other once the driver has it and before it
   reaches claude, so the overlap happens on every run."
  (:require
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.tool-loop :as tool-loop]
    [isaac.agent.mcp.turns :as mcp-turns]
    [isaac.provider.claude-code.api.claude-cli :as sut]
    [speclj.core :refer [after before describe it should=]]))

(def ^:private request
  {:model    "haiku"
   :messages [{:role "user" :content "red"}]
   :tools    [{:type "function" :function {:name "exec__run"}}]})

(defn- run-turn! [session command before-claude tool-fn]
  (let [api (sut/make "claude" {:command command :forward-env [] :session-key session})]
    (tool-loop/run (fn [req] (before-claude) (api/chat-stream api req (fn [_])))
                   (fn [& _] []) request tool-fn {:api api})))

(defn- run-together! [command tool-fn-for]
  (let [ready {"harbor" (promise) "lagoon" (promise)}
        meet  (fn [session]
                (deliver (ready session) true)
                (run! #(deref % 5000 ::alone) (vals ready)))
        turns (mapv (fn [session] (future (run-turn! session command #(meet session) (tool-fn-for session))))
                    (keys ready))]
    (mapv #(deref % 10000 ::hung) turns)))

(describe "claude-cli turns that start together"
  (before (sut/clear-stub!) (sut/clear-invocations!) (sut/clear-fake-cli!))
  (after (sut/clear-fake-cli!) (tool-loop/clear-provider-driver!))

  (it "registers each session with its own tool function"
    (let [owners    (atom {})
          register! mcp-turns/register!]
      (with-redefs [mcp-turns/register! (fn [id turn]
                                          (swap! owners assoc (:session-key turn) ((:tool-fn turn) "exec__run" {}))
                                          (register! id turn))]
        (run-together! "/usr/bin/true" (fn [session] (fn [& _] session))))
      (should= {"harbor" "harbor" "lagoon" "lagoon"} @owners)))

  (it "leaves a turn its tool function when another turn ends first"
    (let [owner     (atom nil)
          register! mcp-turns/register!]
      (with-redefs [mcp-turns/register! (fn [id turn]
                                          (when (= "harbor" (:session-key turn))
                                            (reset! owner ((:tool-fn turn) "exec__run" {})))
                                          (register! id turn))]
        (run-turn! "harbor" "/usr/bin/true"
                   #(run-turn! "lagoon" "/usr/bin/true" (fn []) (fn [& _] "lagoon"))
                   (fn [& _] "harbor")))
      (should= "harbor" @owner))))
