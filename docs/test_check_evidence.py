"""Each corrupt capture must fail in the appropriate category, even with unchanged rows."""
import unittest

import check_evidence as evidence


class EvidenceTest(unittest.TestCase):
    def test_wrong_business_refusal_is_detected(self):
        key = "unsupported-net-interest-margin"
        case = evidence.cases("golden")[key]
        response = dict(evidence.cases("observed-results")[key]["response"], code="FORBIDDEN")
        with self.assertRaisesRegex(ValueError, "wrong decision code"):
            evidence.check_response(case, response)

    def test_detects_corrupted_captures(self):
        case = evidence.cases("golden")["top-loan-kinds"]
        evidence.check_response(case, evidence.read("example-response"))
        for stage, path, wrong in (
            ("intent", "originalQuestion", "A different question"),
            ("retrieval", "tablesUsed", []),
            ("join", "relationshipsUsed", ["other_edge"]),
            ("business-rule", "businessDefinitionsApplied", []),
            ("generation", "parameters", {}),
            ("execution", "result.rowCount", 1),
            ("explanation", "explanation.resultSummary", "The total was 42."),
            ("calibration", "confidence.score", 0.87),
            ("calibration", "relevance.factors.grouping", 1),
            ("calibration", "confidence.reasonCodes", ["APPROVED"]),
        ):
            with self.subTest(path=path):
                response = evidence.read("example-response")
                target = response
                *keys, field = path.split(".")
                for key in keys:
                    target = target[key]
                target[field] = wrong
                if stage == "explanation":
                    response["message"] = wrong
                with self.assertRaisesRegex(ValueError, r"\[" + stage + r"\]"):
                    evidence.check_response(case, response)


if __name__ == "__main__":
    unittest.main()
