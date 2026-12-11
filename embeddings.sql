SELECT
    title,
    to_jsonb(moods) - 'embedding' AS mood_and_colors,
    vector_dims(embedding) AS dims,
    round(vector_norm(embedding)::numeric, 4) AS l2_norm,
    subvector(embedding, 1, 5) AS first_5_dims
FROM moods
ORDER BY created_at DESC;
