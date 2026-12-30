# Textract

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: Textract.<Action>`

Floci emulates the AWS Textract API. By default it returns a dummy response stub: the response shape matches the real AWS Textract contracts so AWS SDK and CLI clients accept the reply without error, and every call returns a fixed set of `Block` objects with synthetic metadata. With OCR turned on (see "Reading documents" below), text detection reads the document's pixels with Tesseract and returns the words it finds.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `DetectDocumentText` | Returns stub PAGE + LINE + WORD blocks |
| `AnalyzeDocument` | Returns stub blocks; `FeatureTypes` accepted but ignored |
| `StartDocumentTextDetection` | Returns a `JobId`; the stub job is immediately SUCCEEDED |
| `GetDocumentTextDetection` | Returns `SUCCEEDED` + stub blocks for a known `JobId` |
| `StartDocumentAnalysis` | Returns a `JobId`; job is immediately SUCCEEDED |
| `GetDocumentAnalysis` | Returns `SUCCEEDED` + stub blocks for a known `JobId` |

`Document` and `DocumentLocation` inputs (bytes or S3 references) are accepted but not parsed.

### Block shape

Each response includes a 3-block hierarchy matching the [AWS Block API shape](https://docs.aws.amazon.com/textract/latest/dg/API_Block.html):

| BlockType | Text | Relationships |
|-----------|------|---------------|
| `PAGE` | *(none)* | CHILD → LINE |
| `LINE` | `"Floci"` | CHILD → WORD |
| `WORD` | `"Floci"` | *(none)* |

Every block includes: `Id` (UUID), `Confidence` (99.9), `Page` (1), and a `Geometry` with `BoundingBox` + 4-point `Polygon`.

### Async job lifecycle

`Start*` operations store a job ID and its result in memory and return the ID immediately. `Get*` calls with a valid job ID return `JobStatus: SUCCEEDED` and the same result every time, so a result can be fetched repeatedly. A job is retained for 7 days, after which it expires and `Get*` returns `InvalidJobIdException`; expired jobs are also swept when a new job is stored. The store is capped at 10,000 jobs: once the cap is reached the oldest job is evicted first, which AWS does not do, so a job that is still inside its 7-day window can read as `InvalidJobIdException` once enough newer jobs exist. Job IDs are not persisted across restarts. Using a `GetDocumentTextDetection` job ID in `GetDocumentAnalysis` (or vice-versa) returns `InvalidJobIdException`.

## Reading documents

Set `FLOCI_SERVICES_TEXTRACT_OCR_ENABLED=true` to read documents for real. Floci builds a helper image (Alpine with Tesseract, Poppler and fonts) the first time, starts one container from it, and reads each document there:

- PDF, PNG, JPEG and TIFF are read; other formats return `UnsupportedDocumentException`, and a file Tesseract cannot read returns `BadDocumentException`.
- A PDF's pages are drawn at 300 dpi and read from their pixels. Its text layer is never used, so a scanned page with a wrong hidden text layer reads as the page shows it.
- Each page gives `PAGE`, `LINE` and `WORD` blocks, with `Geometry.BoundingBox` in fractions of the page and Tesseract's confidence. A page with no text gives a `PAGE` block and no words.
- `DetectDocumentText` and `AnalyzeDocument` take `Bytes` or an `S3Object` up to 10 MB and one page, like AWS. `StartDocumentTextDetection` and `StartDocumentAnalysis` read the S3 object (up to 500 MB) in the background: `Get*` returns `IN_PROGRESS`, then `SUCCEEDED` with `DocumentMetadata.Pages`, or `FAILED` with a `StatusMessage`. Results come 1,000 blocks at a time with `NextToken`. A repeated `ClientRequestToken` returns the same `JobId`.
- Reads run one page a core at a time; a read that takes longer than the timeout returns `ThrottlingException`.

Speed on a 4-core machine is about 0.6 s a typed page, and about 1.2 s a page when many arrive together. Accuracy is Tesseract's: good on clean printed text, weaker than AWS on handwriting and poor scans, and checkbox brackets are often missed. `AnalyzeDocument` returns the detected text only; `FeatureTypes` (tables, forms, queries) are still ignored.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_TEXTRACT_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_TEXTRACT_OCR_ENABLED` | `false` | Read documents with Tesseract instead of returning the stub |
| `FLOCI_SERVICES_TEXTRACT_OCR_IMAGE` | `floci/textract-ocr:local` | Image holding `tesseract`, `pdftoppm` and `pdfinfo`; built from Floci's recipe when missing |
| `FLOCI_SERVICES_TEXTRACT_OCR_TIMEOUT_SECONDS` | `300` | Longest one read may take |
| `AI_MOCK_CONFIG` | unset | Path to a shared mock-response config file — see "Mock Responses" below |

## Mock Responses

`DetectDocumentText` and `AnalyzeDocument` return the same stub `Block` list for every
call by default. To exercise application logic that reads the detected text, point
`AI_MOCK_CONFIG` at a JSON file shared across Textract, Comprehend, and Rekognition:

```json
{
  "textract": {
    "my-bucket/invoice.pdf": {
      "DetectDocumentText": {
        "DocumentMetadata": { "Pages": 1 },
        "Blocks": [{ "BlockType": "LINE", "Id": "line-1", "Confidence": 99.5, "Text": "Invoice Total: $42.00" }],
        "DetectDocumentTextModelVersion": "1.0"
      }
    }
  }
}
```

The lookup key is **`"<Bucket>/<Name>"`** from `Document.S3Object`. A `Bytes`-backed
`Document` has no such key, so mocking only applies to S3Object-based calls — a
`Bytes`-backed request always gets the default stub. The file is re-read when its
modification time changes, so it can be edited without restarting the emulator. A missing
file, an unset `AI_MOCK_CONFIG`, or no matching entry all fall back to the default stub.
The async `Start*`/`Get*` job flow does not support mocking.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# DetectDocumentText
aws textract detect-document-text \
  --document '{"S3Object":{"Bucket":"my-bucket","Name":"test.pdf"}}'

# AnalyzeDocument
aws textract analyze-document \
  --document '{"S3Object":{"Bucket":"my-bucket","Name":"test.pdf"}}' \
  --feature-types TABLES FORMS

# Async: start + poll
JOB_ID=$(aws textract start-document-text-detection \
  --document-location '{"S3Object":{"Bucket":"my-bucket","Name":"test.pdf"}}' \
  --query JobId --output text)

aws textract get-document-text-detection --job-id "$JOB_ID"
```

```python
import boto3

client = boto3.client("textract", endpoint_url="http://localhost:4566")

# Sync
resp = client.detect_document_text(
    Document={"S3Object": {"Bucket": "my-bucket", "Name": "test.pdf"}}
)
for block in resp["Blocks"]:
    print(block["BlockType"], block.get("Text", ""))

# Async
job = client.start_document_text_detection(
    DocumentLocation={"S3Object": {"Bucket": "my-bucket", "Name": "test.pdf"}}
)
result = client.get_document_text_detection(JobId=job["JobId"])
print(result["JobStatus"])  # SUCCEEDED
```

## Out of Scope

- Table, form, query and signature analysis (`AnalyzeDocument` feature types).
- Handwriting detection (`TextType` is always `PRINTED`).
- `AnalyzeExpense`, `AnalyzeID`, `AnalyzeLendingDocument` and other specialized analysis operations.
- `GetAdapterVersion`, `CreateAdapter`, `ListAdapters` (Adapter management API).
- Persistent job storage across restarts.

