"""Audit saved fixtures and score arithmetic. Java tests exercise the AST and PostgreSQL."""
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from functools import lru_cache
import json
from pathlib import Path
import re
import sys

BASE = Path(__file__).resolve().parent


def read(name):
    return json.loads((BASE / (name + ".json")).read_text(encoding="utf-8"), parse_float=Decimal)


@lru_cache(maxsize=1)
def schemas():
    return read("openapi")["components"]["schemas"]


def check(ok, case, stage, reason):
    if not ok:
        raise ValueError(f"{case} [{stage}] {reason}")


def cases(name):
    data = read(name)
    indexed = {case["id"]: case for case in data}
    check(len(data) == len(indexed), name, "intent", "duplicate case ID")
    return indexed


def cell(value):
    if isinstance(value, Decimal):
        return format(value.normalize(), "f")
    return value if isinstance(value, str) else json.dumps(value)


def normalized(rows):
    # Preserve order, duplicates and row boundaries in the golden fixture format.
    return ";".join("|".join(map(cell, row)) for row in rows)


def check_scores(key, r):
    """Check factors, weights, reason codes and bands. This does not estimate accuracy."""
    def verify(name, factors, reasons, value):
        score = r[name]
        rounded = Decimal(value).quantize(Decimal(".01"), rounding=ROUND_HALF_UP)
        level = "HIGH" if rounded >= Decimal(".90") else "MEDIUM" if rounded >= Decimal(".75") else "LOW"
        check(score["factors"] == factors and sorted(score["reasonCodes"]) == sorted(reasons)
              and score["score"] == rounded and score["level"] == level and score["explanation"].strip(),
              key, "calibration", name + " factors, reasons, value or band disagree")

    if r["status"] != "COMPLETED":
        for name in ("confidence", "relevance"):
            verify(name, {"completeAnswer": 0}, [r["code"]],
                   Decimal(".30") if r["status"] == "CLARIFICATION_REQUIRED" else 0)
        return

    inferred = r["relevance"]["reasonCodes"]
    term, period, group = (name in inferred for name in
                           ("INFERRED_TERM", "INFERRED_PERIOD", "INFERRED_GROUPING"))
    metric = Decimal(".6") if term else 1
    date = Decimal(".7") if period else 1
    verify("confidence", dict(metricEvidence=metric, periodEvidence=date, metadata=1,
                              validatedSql=1, execution=1),
           ["INFERRED_TERM" if term else "CATALOG_TERM_MATCH",
            "INFERRED_PERIOD" if period else "PERIOD_CHECKED_OR_ABSENT",
            "METADATA_VERIFIED", "SQL_APPROVED", "QUERY_COMPLETED"],
           (35 * metric + 15 * date + 50) / Decimal(100))

    # None of the golden answers has an unavailable calculation. Only the cap case is partial.
    coverage = Decimal(".25") if r["result"]["truncated"] else 1
    reasons = ["ROW_LIMIT" if coverage < 1 else "REQUEST_MATCHED" if r["result"]["rows"]
               else "EMPTY_RESULT"]
    reasons.extend(code for code, present in (("INFERRED_TERM", term), ("INFERRED_PERIOD", period),
                                              ("INFERRED_GROUPING", group)) if present)
    m, g, p = (Decimal(".8") if flag else 1 for flag in (term, group, period))
    verify("relevance", dict(metric=m, grouping=g, filtersAndPeriod=p, coverage=coverage),
           reasons, (35 * m + 20 * g + 25 * p + 20 * coverage) / Decimal(100))


@lru_cache(maxsize=None)
def catalog(domain, version):
    return read(f"../samples/{domain}-v{version}")


def check_explanation(case, r):
    key = case["id"]
    data = catalog(case["domain"], case["catalogVersion"])
    rules = [d for d in data["businessDefinitions"] if d["id"] in case["rules"]]
    check(len(rules) == len(case["rules"]), key, "business-rule", "rule absent from catalog")
    labels = [rule["term"] for rule in rules] or case["tables"]
    metrics = r["interpretation"]["metrics"]
    check(len(metrics) == 1 and metrics[0] in labels, key, "intent", "metric outside expected metadata")
    sources = case["tables"] + case.get("relationships", []) + [rule["definition"] for rule in rules]
    check(all(source in r["explanation"]["queryRationale"] for source in sources),
          key, "explanation", "missing table, join or rule in rationale")
    rows = r["result"]["rows"]
    summary = r["explanation"]["resultSummary"]
    if not rows:
        grounded = "no matching records" in summary.lower()
    elif any(d["category"] in ("AGGREGATION", "DERIVED") for d in rules):
        grounded = all(re.search(r"(?<![\w.])" + re.escape(cell(value)) + r"(?!\w|\.\d)", summary)
                       for value in rows[0])
    else:
        grounded = f"{len(rows)} matching record" in summary
    check(grounded, key, "explanation", "summary differs from returned cells or record count")


def check_response(case, r):
    key = case["id"]
    if "expectedCode" in case:
        check(r.get("code") == case["expectedCode"], key, "intent", "wrong decision code")
    for field, schema, stage in (("", "QuestionResponse", "intent"), ("result", "QueryResult", "execution"),
                                 ("execution", "Execution", "execution"), ("explanation", "Explanation", "explanation"),
                                 ("interpretation", "Interpretation", "intent"), ("confidence", "Score", "calibration"),
                                 ("relevance", "Score", "calibration")):
        missing = set(schemas()[schema]["required"]) - set(r.get(field, {}) if field else r)
        check(not missing, key, stage, f"missing {schema} fields {sorted(missing)}")
    result, execution, explanation = r["result"], r["execution"], r["explanation"]
    rows, columns = result["rows"], result["columns"]
    complete = case["status"] == "COMPLETED"
    check(r["status"] == case["status"] and r["httpStatus"] == case["httpStatus"]
          and r["domainId"] == case["domain"] and r["requestId"].strip(), key, "intent", "decision or domain")
    check(execution["sqlValidated"] is case.get("expectedValidation", case["expectedExecution"]), key, "generation", "validation flag")
    check(execution["executed"] is case["expectedExecution"] and execution["durationMs"] >= 0
          and len(rows) == result["rowCount"] == execution["returnedRows"]
          and result["truncated"] is execution["truncated"] is case.get("expectedTruncated", False)
          and all(len(row) == len(columns) for row in rows), key, "execution", "row shape, limit or execution")
    for expected, field, stage in (("tables", "tablesUsed", "retrieval"),
                                   ("relationships", "relationshipsUsed", "join"),
                                   ("rules", "businessDefinitionsApplied", "business-rule")):
        names = case.get(expected, []) if complete else []
        check(sorted(r[field]) == sorted(names), key, stage, field + " differ")
    if complete:
        check(r["version"] == case["catalogVersion"] and r["code"] == "OK"
              and r["originalQuestion"] == case["question"] and r["normalizedQuestion"].strip()
              and r["interpretation"]["metrics"] and r["interpretation"]["period"], key, "intent", "interpretation")
        check(r["sql"].upper().startswith("SELECT ") and ";" not in r["sql"] and
              set(re.findall(r":(\w+)", r["sql"])) == set(r["parameters"]),
              key, "generation", "missing SELECT or inconsistent parameter names")
        check(normalized(rows) == case["expectedRows"], key, "execution", "normalized rows differ")
        check((rows and not result["truncated"]) or r["warnings"], key, "execution", "missing result warning")
        check_explanation(case, r)
    else:
        check(not r["sql"] and not r["parameters"] and not rows and not columns
              and not any(r["interpretation"].values()) and not explanation["queryRationale"]
              and r["originalQuestion"] == "[withheld]" and not r["normalizedQuestion"],
              key, "execution", "stopped response disclosed data")
        if "expectedClarification" in case:
            check(r["message"] == case["expectedClarification"], key, "business-rule", "wrong clarification")
    check(explanation["resultSummary"].strip() and explanation["resultSummary"] == r["message"]
          and explanation["limitations"] == r["warnings"], key, "explanation", "summary or limitations")
    check_scores(key, r)


def browser():
    expected, observed = cases("golden"), cases("observed-results")
    check(expected.keys() == observed.keys() and len(expected) >= 29 and "unsupported-net-interest-margin" in expected, "browser", "intent", "case inventory")
    counts, bands = Counter(), Counter()
    for key, case in expected.items():
        capture = observed[key]
        check(all(capture[f] == case[f] for f in ("user", "question", "status", "httpStatus")),
              key, "intent", "caller, question or decision differs")
        if case["expectedExecution"]:
            check(case["referenceSql"].strip(), key, "generation", "missing reference SQL")
            bands[capture["confidenceLevel"]] += 1
        response = capture["response"]
        check_response(case, response)
        for stage, fields in (
            ("intent", {"code": response["code"]}),
            ("retrieval", {"tables": response["tablesUsed"]}),
            ("join", {"relationships": response["relationshipsUsed"]}),
            ("business-rule", {"rules": response["businessDefinitionsApplied"]}),
            ("generation", {"sqlValidated": response["execution"]["sqlValidated"]}),
            ("execution", {"rows": response["result"]["rows"], "executed": response["execution"]["executed"]}),
            ("explanation", {"summary": response["explanation"]["resultSummary"], "warnings": response["warnings"]}),
        ):
            check(all(capture[k] == v for k, v in fields.items()), key, stage, "capture disagrees with response")
        for name in ("confidence", "relevance"):
            score = response[name]
            check(capture[name] == score["score"] and capture[name + "Level"] == score["level"]
                  and capture[name + "Reasons"] == score["reasonCodes"], key, "calibration", name + " capture")
        counts[capture["status"]] += 1
    print(f"{len(expected)} golden cases matched. Decisions {dict(counts)}")
    print(f"Completed confidence bands {dict(bands)}. These are replay checks only.")


def api():
    additional = cases("additional-scenarios")
    check(set(additional) == {"database-timeout", "row-limit"}, "API", "intent", "unexpected case inventory")
    timeout, cap = additional["database-timeout"], additional["row-limit"]
    for case in (timeout, cap):
        expected = dict(case, status=case["expectedStatus"], httpStatus=case["expectedHttpStatus"])
        check_response(expected, case["actual"])
    failure, retry = timeout["actual"], timeout["afterRelease"]
    check(failure["code"] == "DATABASE_ERROR" and not retry["execution"]["cacheHit"]
          and retry["requestId"] != failure["requestId"], timeout["id"], "execution", "timeout or recovery")
    check_response(dict(timeout, status="COMPLETED", httpStatus=200, expectedExecution=True,
                        expectedRows=timeout["expectedRowsAfterRelease"]), retry)
    print("Two API scenarios matched, including recovery after timeout.")
    budget = json.loads((Path(__file__).parent / "query-budget-results.json").read_text())
    check(len(budget) == 2, "budget", "execution", "missing denial")
    for r, code, http, cached, validated in (
        (budget[0], "QUERY_RATE_LIMIT", 429, True, False),
        (budget[1], "QUERY_TOO_EXPENSIVE", 422, False, True)):
        outcome = r["execution"]
        check(r["code"] == code and r["httpStatus"] == http and r["status"] == "REJECTED"
              and outcome["cacheHit"] is cached and outcome["sqlValidated"] is validated
              and not outcome["executed"] and not r["sql"] and not r["parameters"]
              and not r["result"]["rows"], "budget", "execution", "unsafe budget response")
    print("Both private MCP budget refusals matched.")


if __name__ == "__main__":
    try:
        browser()
        api()
    except (OSError, KeyError, TypeError, ValueError, AttributeError, ArithmeticError) as error:
        sys.exit("Evidence check failed — " + str(error))
