using UnityEngine;

/// Touch: 1 finger pan, pinch zoom, 2-finger twist rotate, 2-finger vertical drag tilt. Editor: LMB pan, RMB rotate, wheel zoom.
public class OrbitCamera : MonoBehaviour {
    public Vector3 focus; public float groundY, yaw = 20, pitch = 55, dist = 900;
    void LateUpdate() {
        if (Input.touchCount == 1) Pan(Input.GetTouch(0).deltaPosition);
        else if (Input.touchCount >= 2) {
            Touch a = Input.GetTouch(0), b = Input.GetTouch(1);
            Vector2 pa = a.position - a.deltaPosition, pb = b.position - b.deltaPosition;
            dist *= Mathf.Clamp((pa - pb).magnitude / Mathf.Max((a.position - b.position).magnitude, 1f), .8f, 1.25f);
            yaw += Vector2.SignedAngle(a.position - b.position, pa - pb);
            pitch -= (a.deltaPosition.y + b.deltaPosition.y) * .1f;
        } else {
            if (Input.GetMouseButton(0)) Pan(new Vector2(Input.GetAxis("Mouse X"), Input.GetAxis("Mouse Y")) * 20);
            if (Input.GetMouseButton(1)) { yaw += Input.GetAxis("Mouse X") * 3; pitch -= Input.GetAxis("Mouse Y") * 3; }
            dist *= 1 - Input.mouseScrollDelta.y * .1f;
        }
        pitch = Mathf.Clamp(pitch, 15, 85); dist = Mathf.Clamp(dist, 80, 8000);
        focus.y = Mathf.Lerp(focus.y, groundY, .1f);
        var rot = Quaternion.Euler(pitch, yaw, 0);
        transform.SetPositionAndRotation(focus + rot * new Vector3(0, 0, -dist), rot);
        GetComponent<Camera>().nearClipPlane = Mathf.Max(1f, dist * .02f);
    }
    void Pan(Vector2 d) {
        float s = dist / Screen.height * 1.2f; var fwd = Quaternion.Euler(0, yaw, 0);
        focus -= fwd * new Vector3(d.x * s, 0, d.y * s * 1.4f);
    }
}
