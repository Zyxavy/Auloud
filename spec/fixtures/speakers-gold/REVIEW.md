# Speaker review instructions

You are labelling who speaks each quoted line in the novel excerpts in this
packet. Every quote is one line of spoken dialogue.

Each quote appears under its id. Its paragraph is shown with the quote wrapped
in [[ ]]. The two paragraphs before and the two after give context. Decide who
speaks the words inside [[ ]].

The names list in the packet header comes from an automatic draft and can
contain errors. Use the name the novel itself gives.

## What to answer

Answer ONLY with a YAML list, one item per id in the packet, in packet order.
Each item has exactly these four keys:

- id: the id exactly as the packet writes it, for example ch1-b8-q1
- speaker: the speaker's canonical full name as the novel establishes it, for
  example "Elizabeth Bennet". For a speaker the novel never names, give a short
  description such as "a servant".
- uncertain: true when the text does not settle who speaks, otherwise false.
- reason: one sentence that cites the words that decide it.

Rules:

- Do not guess from position alone. A quote is not someone's line only because
  it follows their speech. The words of the quote, or of a tag such as "she
  said", must decide it.
- Do not skip ids. Every id in the packet gets exactly one item, even when
  uncertain is true.
- Do not add any text before or after the YAML list.

## Example answer

This example uses made-up ids, which do not occur in the packet:

```yaml
- id: ch0-b1-q1
  speaker: "Lydia Vane"
  uncertain: false
  reason: "The tag 'Lydia Vane said' names her directly after the quote."
- id: ch0-b2-q1
  speaker: "a servant"
  uncertain: true
  reason: "Only 'the man at the door' is mentioned, and no tag names the speaker."
```
