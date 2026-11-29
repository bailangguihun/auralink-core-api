ALTER TABLE assistant_citations
 DROP CONSTRAINT assistant_citations_source_type_check,
 ADD CONSTRAINT assistant_citations_source_type_check
  CHECK (source_type IN ('PLATFORM_ARTWORK', 'RAGFLOW_DOCUMENT', 'WEB_RESULT'));
