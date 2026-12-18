\set ON_ERROR_STOP on
WITH accounts AS (
    INSERT INTO app_user(id, login_name, name, role, password_hash)
    SELECT gen_random_uuid(), 'DOCLOAD-' || :'group' || '-' || n, '排版测试学生 ' || n, 'STUDENT', demo.password_hash
    FROM generate_series(1, :users) AS n CROSS JOIN app_user demo
    WHERE demo.login_name = '2026000001' AND demo.password_hash IS NOT NULL
    RETURNING id
)
INSERT INTO student_profile(user_id, college, major, class_name, advisor_id)
SELECT id, '测试学院', '测试专业', '测试班级', (SELECT id FROM app_user WHERE login_name = 'T-DEMO')
FROM accounts;
