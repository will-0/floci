FROM docker.io/library/alpine:3.21
RUN apk add --no-cache tesseract-ocr tesseract-ocr-data-eng poppler-utils font-liberation
COPY textract-ocr.sh /usr/local/bin/textract-ocr
CMD ["sleep", "2147483647"]
