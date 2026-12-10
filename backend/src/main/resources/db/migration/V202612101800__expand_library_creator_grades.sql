ALTER TABLE crm_library_kol DROP CONSTRAINT ck_crm_library_kol_grade;
ALTER TABLE crm_library_kol ADD CONSTRAINT ck_crm_library_kol_grade
    CHECK (grade IS NULL OR grade IN ('S', 'A', 'B', 'C', 'HEAD', 'MID', 'TAIL', 'LV1', 'LV2', 'LV3'));

WITH matched AS (
    SELECT id, CASE upper(regexp_replace(workbook_tier, '[[:space:]]+', '', 'g'))
        WHEN '头部达人' THEN 'HEAD'
        WHEN '腰部达人' THEN 'MID'
        WHEN '尾部达人' THEN 'TAIL'
        WHEN 'HEAD-TIERCREATOR' THEN 'HEAD'
        WHEN 'MID-TIERCREATOR' THEN 'MID'
        WHEN 'TAIL-TIERCREATOR' THEN 'TAIL'
        WHEN 'HEAD' THEN 'HEAD'
        WHEN 'MID' THEN 'MID'
        WHEN 'TAIL' THEN 'TAIL'
        WHEN 'LV1' THEN 'LV1'
        WHEN 'LV2' THEN 'LV2'
        WHEN 'LV3' THEN 'LV3'
    END AS normalized_grade
    FROM crm_library_kol
    WHERE grade IS NULL AND workbook_tier IS NOT NULL AND NOT is_deleted
)
UPDATE crm_library_kol AS creator
SET grade = matched.normalized_grade, workbook_tier = NULL
FROM matched
WHERE creator.id = matched.id AND matched.normalized_grade IS NOT NULL;
