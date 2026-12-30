(ns isaac.provider.claude-code.mid-turn-spec
  "Input that arrives while `claude` works goes to it on its open stdin
   (isaac-vsed). Real /bin/sh stand-ins for claude: they read stdin line by
   line and echo a message the way --replay-user-messages does."
  (:require
    [cheshire.core :as json]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.agent.bridge.cancellation :as bridge-cancel]
    [isaac.agent.llm.api.protocol :as api]
    [isaac.agent.llm.tool-loop :as tool-loop]
    [isaac.provider.claude-code.api.claude-cli :as sut]
    [speclj.core :refer [after before describe it should= should-contain should-not-contain]]))

(def ^:private dir (atom nil))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "claude-mid" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- rm-rf [f]
  (when (.isDirectory f) (doseq [c (.listFiles f)] (rm-rf c)))
  (.delete f))

(defn- sh-quote [s] (str "'" (str/replace s "'" "'\\''") "'"))
(defn- emit [m] (str "printf '%s\\n' " (sh-quote (json/generate-string m)) "\n"))
(defn- delta [s] (emit {:type "stream_event" :event {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text s}}}))
(defn- result [s] (emit {:type "result" :result s :usage {:input_tokens 10 :output_tokens 2}}))
(defn- touch [name] (str "touch " (sh-quote (.getPath (io/file @dir name))) "\n"))
(def ^:private read-message "IFS= read -r line\n")
(def ^:private echo-message "printf '%s\\n' \"$line\" | sed 's/}$/,\"isReplay\":true}/'\n")
(def ^:private wait-for-eof "cat >/dev/null\n")

(defn- script! [& body]
  (let [f (io/file @dir "claude")]
    (spit f (str "#!/bin/sh\n" (str/join body)))
    (.setExecutable f true)
    (.getPath f)))

(defn- await-file! [name]
  (let [deadline (+ (System/nanoTime) 3000000000)]
    (while (and (not (.exists (io/file @dir name))) (< (System/nanoTime) deadline))
      (Thread/sleep 5))))

(defn- waiting-room
  "The drive's side: a room requests wait in, and what the turn took from it."
  []
  (let [waiting (atom []) listener (atom nil) absorbed (atom [])]
    {:waiting  waiting
     :absorbed absorbed
     :listener listener
     :arrive!  (fn [id text] (swap! waiting conj {:id id :content text}) (when-let [f @listener] (f)))
     :hooks    {:waiting    (fn [] @waiting)
                :on-waiting (fn [f] (reset! listener f) #(reset! listener nil))
                :absorb!    (fn [{:keys [id]} answer]
                              (swap! waiting (partial filterv #(not= id (:id %))))
                              (swap! absorbed conj [id answer]))}}))

(def ^:private request
  {:model "haiku" :messages [{:role "user" :content "red"}]
   :tools [{:type "function" :function {:name "exec__run"}}]})

(defn- run-turn! [command hooks & [opts]]
  (let [api (sut/make "claude" {:command command :forward-env [] :session-key "harbor"})]
    (tool-loop/run (fn [req] (api/chat-stream api req (fn [_]))) (fn [& _] []) request (fn [& _] "ok")
                   (merge {:api api :mid-turn hooks} opts))))

(defn- finished [turn] (deref turn 5000 ::hung))

(describe "claude-cli mid-turn input"
  (before (sut/clear-stub!) (sut/clear-invocations!) (sut/clear-fake-cli!) (bridge-cancel/clear!) (reset! dir (temp-dir)))
  (after (bridge-cancel/clear!) (tool-loop/clear-provider-driver!) (rm-rf @dir))

  (it "hands over a message while claude works, and absorbs it when claude reads it"
    (let [room (waiting-room)
          turn (future (run-turn! (script! read-message (touch "working") read-message echo-message
                                           (delta "blue") (result "blue") wait-for-eof)
                                  (:hooks room)))]
      (await-file! "working")
      ((:arrive! room) "m1" "wait no, blue")
      (should= "blue" (get-in (finished turn) [:response :content]))
      (should= [["m1" nil]] @(:absorbed room))
      (should= nil @(:listener room))))

  (it "stores the first answer with a message read after it, and replies with the second"
    (let [room   (waiting-room)
          cycles (atom [])
          turn   (future (run-turn! (script! read-message (touch "working") (delta "Red it is.") read-message
                                             (result "Red it is.") echo-message
                                             (delta "Blue, then.") (result "Blue, then.") wait-for-eof)
                                    (:hooks room)
                                    {:on-cycle (fn [phase _ r] (swap! cycles conj [phase (when (= :end phase) (:content r))]))}))]
      (await-file! "working")
      ((:arrive! room) "m1" "wait no, blue")
      (should= "Blue, then." (get-in (finished turn) [:response :content]))
      (should= [["m1" "Red it is."]] @(:absorbed room))
      (should= [[:start nil] [:end "Red it is."] [:start nil] [:end "Blue, then."]] @cycles)))

  (it "takes in two messages in the order they arrived"
    (let [room (waiting-room)
          turn (future (run-turn! (script! read-message (touch "working") read-message echo-message read-message echo-message
                                           (result "done") wait-for-eof)
                                  (:hooks room)))]
      (await-file! "working")
      ((:arrive! room) "m1" "one")
      ((:arrive! room) "m2" "two")
      (should= "done" (get-in (finished turn) [:response :content]))
      (should= [["m1" nil] ["m2" nil]] @(:absorbed room))))

  (it "closes stdin after the answer, so a turn with no mid-turn input ends"
    (let [room (waiting-room)]
      (should= "red" (get-in (finished (future (run-turn! (script! read-message (result "red") wait-for-eof) (:hooks room))))
                             [:response :content]))
      (should= [] @(:absorbed room))))

  (it "closes stdin after an error result"
    (let [room (waiting-room)
          res  (finished (future (run-turn! (script! read-message
                                                     (emit {:type "result" :is_error true :result "You've hit your session limit"})
                                                     wait-for-eof)
                                            (:hooks room))))]
      (should= true (:unavailable? res))))

  (it "leaves a message waiting when the turn is stopped before claude reads it"
    (let [room (waiting-room)
          _    (bridge-cancel/begin-turn! "harbor")
          turn (future (run-turn! (script! read-message (touch "working") read-message (touch "handed") "sleep 20 & wait $!\n")
                                  (:hooks room) {:cancelled? #(bridge-cancel/cancelled? "harbor")}))]
      (await-file! "working")
      ((:arrive! room) "m1" "wait no, blue")
      (await-file! "handed")
      (bridge-cancel/cancel! "harbor")
      (should= true (:cancelled? (finished turn)))
      (should= [] @(:absorbed room))
      (should= ["m1"] (mapv :id @(:waiting room)))))

  (it "leaves a message waiting, and ends the turn, when claude never reads it"
    (with-redefs [sut/unread-timeout-ms 50]
      (let [room (waiting-room)
            turn (future (run-turn! (script! read-message (touch "working") read-message (result "red") wait-for-eof)
                                    (:hooks room)))]
        (await-file! "working")
        ((:arrive! room) "m1" "wait no, blue")
        (should= "red" (get-in (finished turn) [:response :content]))
        (should= [] @(:absorbed room)))))

  (it "asks for the echo only on a turn that can take input"
    (let [flags (fn [] (:argv (last (sut/invocations))))]
      (run-turn! (script! read-message (result "red") wait-for-eof) (:hooks (waiting-room)))
      (should-contain "--replay-user-messages" (flags))
      (run-turn! (script! wait-for-eof (result "red")) nil)
      (should-not-contain "--replay-user-messages" (flags)))))
