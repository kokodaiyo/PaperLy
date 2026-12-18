-- 只在 local profile 加载。重复启动不会覆盖学生已保存的草稿。
INSERT INTO app_user(id, login_name, name, role) VALUES
('00000000-0000-0000-0000-000000000002', 'T-DEMO', '演示导师', 'TEACHER'),
('00000000-0000-0000-0000-000000000001', '2026000001', '演示学生', 'STUDENT')
ON CONFLICT DO NOTHING;

INSERT INTO student_profile(user_id, college, major, class_name, advisor_id) VALUES
('00000000-0000-0000-0000-000000000001', '计算机学院', '计算机科学与技术', '2026级一班',
 '00000000-0000-0000-0000-000000000002')
ON CONFLICT DO NOTHING;
