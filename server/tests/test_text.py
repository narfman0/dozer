from dozer_server.config import DEFAULT_NAMES
from dozer_server.text import SentenceChunker, clean_for_speech, is_addressed, is_noise


def test_name_is_found_anywhere_and_in_near_misses():
    for text in ["Dozer, what is the capital of France?", "What time is it dozer?", "What time is it? Dozer.",
                 "Okay, so, Doza, how long is a marathon?", "Is that Dozer's idea?"]:
        assert is_addressed(text, DEFAULT_NAMES), text


def test_those_are_plus_a_command_word_counts_as_the_name_when_loose():
    heard = ["Those are count to three", "Those are describe ogula from D&D", "Those are, describe Agilla from D and D.",
             "Hey, those are tell me a joke.", "Dows are count to three.", "Those are how many decks do I have?"]
    for text in heard:
        assert is_addressed(text, DEFAULT_NAMES, loose=True), text
        assert not is_addressed(text, DEFAULT_NAMES), text
    real = ["Those are my shoes by the door.", "Those are the ones I wanted to show you.", "Those are clean.",
            "Those are counted every Thursday.", "I think those are tell-tale signs.", "I might doze off.",
            "We said those are count nouns."]
    for text in real:
        assert not is_addressed(text, DEFAULT_NAMES, loose=True), text


def test_ambient_speech_is_not_addressed():
    for text in ["I think we should move the hay before it rains tomorrow.", "The bulldozer is stuck.", ""]:
        assert not is_addressed(text, DEFAULT_NAMES), text


def test_noise_filter_drops_whisper_filler_but_keeps_short_answers():
    for text in ["", " . ", "Thank you.", "you", "Thanks for watching!"]:
        assert is_noise(text), text
    for text in ["Yes.", "No", "Okay.", "Move the hay."]:
        assert not is_noise(text), text


def test_echo_is_the_reply_coming_back_and_not_a_new_request():
    from dozer_server.text import is_echo
    reply = ["The capital of France is Paris.", "It is on the Seine."]
    assert is_echo("capital of France is Paris", reply)
    assert not is_echo("Stop.", reply)
    assert not is_echo("No, the capital of Spain.", reply)
    assert not is_echo("anything", [])


def test_clean_for_speech_strips_markup_and_links():
    assert clean_for_speech("**Paris** is [here](https://x.y/z), see https://a.b") == "Paris is here, see a link"
    assert clean_for_speech("- first item") == "first item"


def _run(deltas):
    c = SentenceChunker()
    out = []
    for d in deltas:
        out += c.feed(d)
    return out + c.flush()


def test_chunker_emits_sentences_as_they_complete():
    c = SentenceChunker()
    assert c.feed("The capital of Fra") == []
    assert c.feed("nce is Paris. It has") == ["The capital of France is Paris."]
    assert c.feed(" about 2.1 million people") == []
    assert c.flush() == ["It has about 2.1 million people"]


def test_chunker_merges_tiny_fragments_and_splits_lines():
    assert _run(["No. That is wrong.\nSecond line here"]) == ["No. That is wrong.", "Second line here"]


def test_chunker_replaces_code_blocks():
    out = _run(["Run this:\n```bash\nrm -rf", " /tmp/x\n``", "`\nThen you are done."])
    assert out == ["Run this:", "Code omitted.", "Then you are done."]
    assert "rm" not in " ".join(out)
