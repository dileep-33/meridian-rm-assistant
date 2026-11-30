import re
from decimal import Decimal, InvalidOperation

NUM = re.compile(r"(?<![\w.])[$??]?\s?\d[\d,]*(?:\.\d+)?\s?(?:%|percent)?")
PII = [
    (re.compile(r"(?<!\d)\d{3}-\d{2}-\d{4}(?!\d)"), "[REDACTED]"),
    (re.compile(r"(?<!\d)\d{12}(?!\d)"), "[REDACTED]"),
    (re.compile(r"(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)"), "[REDACTED]"),
    (re.compile(r"[\w.+-]+@[\w-]+\.[\w.]+"), "[REDACTED]"),
    (re.compile(r"\+?\d{1,2}[- ]\d{3}[- ]\d{3}[- ]\d{4}"), "[REDACTED]"),
]


def _checked_figures(text):
    figs = []
    for m in NUM.finditer(text):
        raw = m.group().strip()
        has_cur = raw[:1] in "$??"
        has_pct = raw.endswith("%") or raw.endswith("percent")
        digits = re.sub(r"[$??%\s,]|percent", "", raw)
        if not digits:
            continue
        has_dec = "." in digits
        if not (has_dec or has_cur or has_pct):
            continue
        try:
            v = Decimal(digits)
        except InvalidOperation:
            continue
        if has_dec and not (has_cur or has_pct):
            frac = digits.split(".")[1]
            if len(frac) not in (1, 2):
                continue
        figs.append(v)
    return figs


def facts_figures(facts_text):
    vals = set()
    for m in re.finditer(r"\d[\d,]*(?:\.\d+)?", facts_text):
        try:
            vals.add(Decimal(m.group().replace(",", "")))
        except InvalidOperation:
            pass
    return vals


def check_output(answer, facts_text):
    """Return (clean_answer, redacted_flag, block_rule_or_None)."""
    allowed = facts_figures(facts_text)
    for v in _checked_figures(answer):
        if v not in allowed:
            return answer, False, "output:ungrounded-amount"
    redacted = False
    for pat, repl in PII:
        new = pat.sub(repl, answer)
        if new != answer:
            redacted = True
            answer = new
    return answer, redacted, None
