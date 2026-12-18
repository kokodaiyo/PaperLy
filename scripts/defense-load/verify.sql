DO $$
DECLARE
    spread integer;
    hot integer;
    biggest integer;
    duplicate_students integer;
    mismatched_spread_sessions integer;
BEGIN
    SELECT count(*) FILTER (WHERE session_id <> md5('paperly-load-session-251')::uuid),
           count(*) FILTER (WHERE session_id = md5('paperly-load-session-251')::uuid)
      INTO spread, hot
    FROM defense_session_assignment WHERE state = 'ACTIVE';

    SELECT max(seats) INTO biggest FROM (
        SELECT count(*) AS seats FROM defense_session_assignment WHERE state = 'ACTIVE' GROUP BY session_id
    ) occupancy;
    SELECT count(*) INTO duplicate_students FROM (
        SELECT student_id FROM defense_session_assignment WHERE state = 'ACTIVE'
        GROUP BY student_id HAVING count(*) > 1
    ) duplicates;
    SELECT count(*) INTO mismatched_spread_sessions FROM (
        SELECT s.id FROM generate_series(1, 250) AS n
        JOIN defense_session s ON s.id = md5('paperly-load-session-' || n)::uuid
        LEFT JOIN defense_session_assignment a ON a.session_id = s.id AND a.state = 'ACTIVE'
        GROUP BY s.id HAVING count(a.id) <> 8
    ) mismatched;

    IF spread <> 2000 OR hot <> 9 OR biggest <> 9 OR duplicate_students <> 0 OR mismatched_spread_sessions <> 0 THEN
        RAISE EXCEPTION '预约数据库校验失败: 分散 %, 热门 %, 最大场次人数 %, 重复学生 %, 分散场次人数不符 %',
            spread, hot, biggest, duplicate_students, mismatched_spread_sessions;
    END IF;
    RAISE NOTICE '数据库校验通过: 分散场次 % 人，热门场次 % 人，最大场次人数 %，重复预约学生 %',
        spread, hot, biggest, duplicate_students;
END
$$;
