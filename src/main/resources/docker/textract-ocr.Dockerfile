FROM docker.io/library/alpine:3.21
RUN apk add --no-cache tesseract-ocr tesseract-ocr-data-eng poppler-utils font-liberation
CMD ["sleep", "2147483647"]
