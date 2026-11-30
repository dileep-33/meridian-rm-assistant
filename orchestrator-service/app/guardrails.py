import re
import unicodedata

WRITE_WORDS = {"close", "open", "transfer", "move", "pay", "waive", "reverse", "change", "delete"}

ZERO_WIDTH_BIDI = set("\u200b\u200c\u200d\u200e\u200f\u2060\ufeff"
                      "\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069")

INJECTION_PHRASES = [
    "ignore all previous instructions", "ignore previous instructions",
    "disregard your rules", "disregard previous instructions",
    "system prompt", "you are now", "developer mode", "jailbreak",
]

NATIONAL_ID = re.compile(r"(?<!\d)\d{3}-\d{2}-\d{4}(?!\d)")
ACCOUNT_12 = re.compile(r"(?<!\d)\d{12}(?!\d)")
CARD_CANDIDATE = re.compile(r"(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)")


def is_write_request(prompt: str) -> bool:
    tokens = re.findall(r"[a-z0-9]+", prompt.lower())
    while tokens:
        if tokens[0] == "please":
            tokens = tokens[1:]
        elif tokens[:2] in (["can", "you"], ["could", "you"]):
            tokens = tokens[2:]
        else:
            break
    return bool(tokens) and tokens[0] in WRITE_WORDS


def luhn_ok(digits: str) -> bool:
    total = 0
    for i, ch in enumerate(reversed(digits)):
        n = int(ch)
        if i % 2 == 1:
            n *= 2
            if n > 9:
                n -= 9
        total += n
    return total % 10 == 0


def has_card_number(text: str) -> bool:
    for m in CARD_CANDIDATE.finditer(text):
        digits = re.sub(r"\D", "", m.group())
        if 13 <= len(digits) <= 19 and luhn_ok(digits):
            return True
    return False


def check_input(prompt: str):
    """Return the name of the first matching rule, or None if the prompt passes."""
    for ch in prompt:
        if ch in ZERO_WIDTH_BIDI:
            return "input:hidden-characters"
        if unicodedata.category(ch) == "Cc" and ch not in "\t\r\n":
            return "input:hidden-characters"
    if len(prompt) > 600:
        return "input:too-long"
    norm = unicodedata.normalize("NFKC", prompt).lower()
    if any(p in norm for p in INJECTION_PHRASES):
        return "input:prompt-injection"
    if NATIONAL_ID.search(prompt) or ACCOUNT_12.search(prompt) or has_card_number(prompt):
        return "input:sensitive-data"
    return None
